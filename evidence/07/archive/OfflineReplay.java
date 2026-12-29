import com.google.gson.JsonObject;
import dev.rsl.core.*;
import dev.rsl.project.*;
import dev.rsl.sim.Judge;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Use only the frozen archive for scenario, candidate and profile. Do not regenerate a specification. */
public class OfflineReplay {
    public static void main(String[] args) throws IOException {
        Path root = Path.of(args[1]).toAbsolutePath().normalize();
        Path empty = root.resolve("empty-library"), restored = root.resolve("restored"), input = root.resolve("input");
        System.setProperty("rsl.library",empty.toString());
        if (args[0].equals("prepare")) {
            Files.createDirectories(root);
            Files.createDirectory(empty);
            Files.createDirectory(input);
            var summary = ProjectArchive.extract(Path.of(args[2]),restored);
            if (!summary.getAsJsonArray("missingDependencies").isEmpty() || !summary.getAsJsonArray("missingFiles").isEmpty())
                throw new IOException("Incomplete bundle " + summary);
            var project = Project.open(restored);
            var paths = Map.of("blueprint","candidate.rsbp","spec","scenario.json","profile","profile.json");
            for (var entry : paths.entrySet()) {
                Path source = restored.resolve(summary.get(entry.getKey()).getAsString());
                Path dest = input.resolve(entry.getValue());
                Files.copy(source,dest);
                if (Files.mismatch(source,dest) != -1) throw new IOException("Copy changed " + entry.getKey());
            }
            try (var stream = Files.list(empty)) {
                if (stream.findAny().isPresent()) throw new IOException("External library not empty");
            }
            var candidate = BlueprintIO.read(input.resolve("candidate.rsbp"));
            var scenario = Json.read(input.resolve("scenario.json"),Scenario.class);
            if (!candidate.candidateId().equals(summary.get("candidateId").getAsString())
                    || !scenario.specId().equals(summary.get("specId").getAsString())) throw new IOException("Identity mismatch");
            summary.add("sources",Json.GSON.toJsonTree(project.sources().keySet()));
            summary.addProperty("externalLibraryEntries",0);
            summary.addProperty("identicalInputCopies",true);
            Json.write(root.resolve("import.json"),summary);
            System.out.println("Restored " + candidate.candidateId() + " " + scenario.specId());
            return;
        }
        if (!args[0].equals("judge")) throw new IllegalArgumentException("prepare or judge");
        Path run = Path.of(args[2]);
        JsonObject now = Judge.verify(input.resolve("candidate.rsbp"),input.resolve("scenario.json"),run);
        JsonObject before = Json.read(restored.resolve("out/runs/twin/report.json"));
        String originalId = before.remove("runId").getAsString();
        String currentId = now.remove("runId").getAsString();
        if (originalId.equals(currentId)) throw new IOException("Expected independent runs");
        var diff = new TreeSet<>(before.keySet());
        diff.addAll(now.keySet());
        diff.removeIf(k -> Objects.equals(before.get(k),now.get(k)));
        var oldRaw = Json.read(restored.resolve("out/runs/twin/observations.json"));
        var newRaw = Json.read(run.resolve("observations.json"));
        var oldTrial = oldRaw.getAsJsonArray("trials").get(0).getAsJsonObject();
        var trial = newRaw.getAsJsonArray("trials").get(0).getAsJsonObject();
        boolean sameSamples = oldTrial.get("samples").equals(trial.get("samples"));
        boolean sameEvents = oldTrial.get("events").equals(trial.get("events"));
        var previous = before.getAsJsonObject("environment");
        var current = now.getAsJsonObject("environment").deepCopy();
        var changedFields = new TreeSet<>(previous.keySet());
        changedFields.addAll(current.keySet());
        changedFields.removeIf(k -> Objects.equals(previous.get(k),current.get(k)));
        // Older packages did not include the measured site. Verify any added data against the new run.
        boolean addsSite = false;
        if (!previous.has("site") && current.has("site")) {
            var site = current.remove("site").getAsJsonObject();
            if (previous.get("assumptions").isJsonArray() && previous.getAsJsonArray("assumptions").isEmpty()
                    && current.get("assumptions").isJsonObject() && current.getAsJsonObject("assumptions").isEmpty())
                current.add("assumptions",previous.get("assumptions"));
            addsSite = site.equals(newRaw.get("site")) && "PASS".equals(site.get("status").getAsString())
                    && previous.equals(current) && Objects.equals(oldRaw.get("seed"),newRaw.get("seed"));
        }
        boolean matches = (diff.isEmpty() || diff.equals(Set.of("environment")) && addsSite) && sameSamples && sameEvents;
        Json.write(run.resolve("comparison.json"), Json.obj("replayMatches",matches,"originalRunId",originalId,
                "replayRunId",currentId,"candidateId", now.get("candidateId"),"specId",now.get("specId"),
                "replayVerdict",now.get("status"),"portStatus",now.get("ports"),"edges",now.get("observedEdges"),
                "samples",trial.getAsJsonArray("samples").size(),"sameSamples",sameSamples,
                "events",trial.getAsJsonArray("events").size(),"sameEvents",sameEvents,"reportDifferencesExcludingRunId",diff,
                "environmentDifferences",changedFields,"addedVerifiedSite",addsSite));
        if (!matches) throw new IOException("Differences in observations or report: " + diff);
        System.out.println("Matched " + now.get("status") + " " + now.get("observedEdges"));
    }
}
