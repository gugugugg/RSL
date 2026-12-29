package dev.rsl.history;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Reproduction of the controlled scheduled-tick / moving item / hopper experiment. */
public final class History {
    private History() {}

    @FunctionalInterface
    public interface Launcher {
        void run(String mode, String runId, String input) throws Exception;
    }

    public static JsonObject capture(Path results, Launcher launcher) throws Exception {
        Files.createDirectories(results);
        if (!Files.isRegularFile(results.resolve("profile/profile.json"))) launcher.run("profile", "profile", "baseline");
        launcher.run("baseline", "baseline", "baseline");
        var original = Trace.load(results.resolve("baseline"));
        original.index();
        boolean verifiedCut = false;
        for (var mode : List.of("resume", "branch-origin", "branch", "missing", "profile-mismatch", "swap")) {
            boolean fork = mode.equals("branch") || mode.equals("branch-origin");
            if (fork && !verifiedCut) continue;
            launcher.run(mode, mode, "baseline");
            if (fork) continue;
            var attempt = Trace.load(results.resolve(mode));
            boolean restored = snapshot(original, attempt) && original.difference(attempt) == null;
            if (mode.equals("resume")) verifiedCut = restored;
            if (attempt.field("source").equals("snapshot") && !restored) {
                // Never replace the failed continuation. A distinct JVM installs the initial apparatus again.
                launcher.run("baseline", mode + "-l2", "baseline");
            }
        }
        return verify(results);
    }

    public static JsonObject compare(Path reference, Path candidate) throws IOException {
        if(TrialArchive.exists(reference) && TrialArchive.exists(candidate))
            return TrialArchive.compare(TrialArchive.read(reference),TrialArchive.read(candidate),null,null);
        var a = Trace.load(Files.isRegularFile(reference)?reference.getParent():reference);
        var b = Trace.load(Files.isRegularFile(candidate)?candidate.getParent():candidate);
        var diff = a.difference(b);
        return Json.obj("reference", a.field("runId"), "runId", b.field("runId"),
                "identical", diff == null, "firstDifference", diff);
    }

    public static JsonObject show(Path run, int gt, String phase) throws IOException {
        return show(run,gt,phase,null);
    }
    public static JsonObject show(Path run, int gt, String phase, String trial) throws IOException {
        if(TrialArchive.exists(run))return TrialArchive.show(run,gt,phase,trial);
        return Trace.view(Files.isRegularFile(run)?run.getParent():run, gt, phase);
    }

    private static boolean snapshot(Trace original, Trace t) {
        return t.field("source").equals("snapshot") && t.field("parentRunId").equals(original.field("runId"))
                && t.integer("startedAt") == 2 && t.integer("initialEventCursor") == 4 && t.integer("initialScriptCursor") == 1
                && !t.field("processId").equals(original.field("processId"))
                && t.field("imageProfileId").equals(original.field("profileId"));
    }

    private static boolean restarted(Trace original, Trace t) {
        return t.integer("startedAt") == 0 && t.integer("initialEventCursor") == 0 && t.integer("initialScriptCursor") == 0
                && !t.field("processId").equals(original.field("processId")) && original.difference(t) == null;
    }

    private static JsonObject assess(Trace original, Trace t) throws IOException {
        var diff = original.difference(t);
        var result = Json.obj("runId", t.field("runId"), "source", t.field("source"),
                "samples", t.samples(), "events", t.events(), "level", "L1", "verified", false);
        if (diff != null) result.add("firstDifference", diff);
        if (t.field("source").equals("L2-restart")) {
            result.addProperty("reason", t.field("missing"));
            result.addProperty("fallbackRunId", t.field("runId"));
            if (restarted(original, t)) result.addProperty("level", "L2");
        } else if (snapshot(original, t) && diff == null) {
            result.addProperty("level", "L3");
            result.addProperty("interval", "pre(2)..post(40)");
        } else {
            var fallback = t.directory().resolveSibling(t.field("runId") + "-l2");
            if (Files.exists(fallback.resolve("measurement.json"))) {
                var fresh = Trace.load(fallback);
                fresh.index();
                result.addProperty("fallbackRunId", fresh.field("runId"));
                var fallbackDiff = original.difference(fresh);
                if (fallbackDiff != null) result.add("fallbackDifference", fallbackDiff);
                if (fresh.field("source").equals("initial") && !fresh.field("processId").equals(t.field("processId"))
                        && restarted(original, fresh)) result.addProperty("level", "L2");
            }
        }
        result.addProperty("verified", !result.get("level").getAsString().equals("L1"));
        return result;
    }

    private static JsonObject branch(Trace original, Trace fromStart, Trace branched) {
        var diff = fromStart.difference(branched);
        var actions = branched.frames().stream().filter(f -> f.gt() == 2 && f.phase().equals("action")
                && f.text().contains("\tdrive\tB\t1\ttrue\tfalse")).count();
        var before = branched.frames().stream().filter(f -> f.boundary() && f.gt() == 2 && f.phase().equals("pre")).findFirst();
        boolean sameCut = before.isPresent() && original.frames().contains(before.get());
        var fall = branched.frames().stream().filter(f -> f.text().endsWith("\tpower\tB\t5\t15\t0"))
                .mapToInt(Trace.Frame::gt).findFirst().orElse(-1);
        boolean verified = snapshot(original, branched) && sameCut && diff == null
                && fromStart.integer("startedAt") == 0 && fromStart.field("source").equals("initial")
                && !fromStart.field("processId").equals(branched.field("processId"))
                && actions == 1 && fall == 16 && branched.field("forkAt").equals("pre(2)");
        var result = Json.obj("runId", branched.field("runId"), "parentRunId", branched.field("parentRunId"),
                "reference", fromStart.field("runId"), "level", "BRANCH", "verified", verified,
                "forkAt", branched.field("forkAt"), "sameInitialBoundary", sameCut, "driveCountAtFork", actions,
                "fallGt", fall, "samples", branched.samples(), "events", branched.events());
        if (diff != null) result.add("firstDifference", diff);
        return result;
    }

    public static JsonObject verify(Path results) throws IOException {
        var baseline = Trace.load(results.resolve("baseline"));
        baseline.index();
        var coverage = Json.read(results.resolve("baseline/coverage.json"));
        var profile = Json.read(results.resolve("profile/profile.json")).get("profileId").getAsString();
        boolean ok = baseline.gap() == null && baseline.samples() == 82 && baseline.events() == 28
                && baseline.field("profileId").equals(profile) && baseline.field("source").equals("initial")
                && coverage.getAsJsonArray("pending").size() == 2 && coverage.get("boundary").getAsString().equals("pre(2)")
                && Files.isRegularFile(results.resolve("baseline/boundary.rssp"))
                && Files.size(results.resolve("baseline/boundary.rssp")) > 0;
        var cases = new JsonObject();
        for (var name : List.of("resume", "missing", "profile-mismatch", "swap")) {
            var t = Trace.load(results.resolve(name));
            t.index();
            var result = assess(baseline, t);
            cases.add(name, result);
            ok &= result.get("level").getAsString().equals(name.equals("resume") ? "L3" : "L2");
            ok &= switch (name) {
                case "missing" -> t.field("missing").equals("blockTicks");
                case "profile-mismatch" -> t.field("missing").equals("profileId") && !profile.equals(t.field("imageProfileId"));
                case "swap" -> result.has("firstDifference") && result.getAsJsonObject("firstDifference").has("seq")
                        && result.getAsJsonObject("firstDifference").get("seq").getAsInt() == 5
                        && result.getAsJsonObject("firstDifference").get("gt").getAsInt() == 4;
                default -> true;
            };
        }
        JsonObject fork;
        if (cases.getAsJsonObject("resume").get("level").getAsString().equals("L3")) {
            var origin = Trace.load(results.resolve("branch-origin"));
            var fromCut = Trace.load(results.resolve("branch"));
            origin.index();
            fromCut.index();
            fork = branch(baseline, origin, fromCut);
        } else {
            fork = Json.obj("level", "BRANCH", "verified", false, "reason", "Unverified parent boundary");
        }
        cases.add("branch", fork);
        ok &= fork.get("verified").getAsBoolean();
        var summary = Json.obj("status", ok ? "PASS" : "NOT_VERIFIED", "baseline", baseline.field("runId"),
                "profileId", profile, "interval", "pre(2)..post(40)", "conditions", baseline.meta().get("conditions"),
                "fixture", baseline.field("fixture"), "notCaptured", coverage.get("notCaptured"), "comparisons", cases);
        Json.write(results.resolve("history.json"), summary);
        return summary;
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[1]).toAbsolutePath().normalize();
        JsonObject result = switch (args[0]) {
            case "capture" -> capture(root, (mode, id, input) -> {
                var cmd = new ArrayList<>(List.of("pwsh", "-File", "scripts/Run-World.ps1", "-Results", root.toString(),
                        "-Mode", mode, "-Id", id, "-InputPath", input));
                if (List.of(args).contains("--offline")) cmd.add("-Offline");
                if (new ProcessBuilder(cmd).inheritIO().start().waitFor() != 0) throw new IOException("World failed: " + id);
            });
            case "verify" -> verify(root);
            case "show" -> show(root, Integer.parseInt(args[2]), args[3]);
            case "compare" -> compare(root, Path.of(args[2]));
            default -> throw new IllegalArgumentException("Expected capture, verify, show or compare");
        };
        System.out.println(Json.PRETTY.toJson(result));
        if (result.has("status") && !result.get("status").getAsString().equals("PASS")) System.exit(1);
    }
}
