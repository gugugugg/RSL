import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Json;
import dev.rsl.tools.RslApi;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Exercise the actual assistant revision, including a consumer in a separate project. */
public class CandidateReview {
    static final String ID = "review/twin-fixed", VERSION = "0.1.0";
    static void check(boolean ok, Object detail) {
        if (!ok) throw new AssertionError(detail);
    }

    static void copy(Path from, Path to) throws IOException {
        try (var files = Files.walk(from)) {
            for (var file : files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                var target = to.resolve(from.relativize(file));
                Files.createDirectories(target.getParent());
                Files.copy(file, target);
            }
        }
    }

    static JsonArray search(RslApi api, Path project, boolean includeCandidates, int maxVolume) throws Exception {
        var query = obj("project",project.toString(),"query",ID);
        if (includeCandidates) query.addProperty("includeCandidates",true);
        if (maxVolume > 0) {
            query.add("interfaces",Json.GSON.toJsonTree(List.of("Signal<Bool>")));
            query.addProperty("kind","machine");
            query.addProperty("maxVolume",maxVolume);
        }
        return api.execute("library_search",query).getAsJsonArray("results");
    }

    static Map<String,String> ports(Blueprint bp) {
        var result = new TreeMap<String,String>();
        for (var p : bp.ports()) result.put(p.name(),p.direction()+p.type()+p.part()+p.pos()+p.face());
        return result;
    }

    public static void main(String[] args) throws Exception {
        Path verification = Path.of(args[0]).toAbsolutePath();
        Path work = Files.createDirectory(Path.of(args[1]).toAbsolutePath());
        Path source = verification.getParent().resolve("twin"), project = work.resolve("project");
        Path library = work.resolve("library"), consumer = work.resolve("consumer");
        System.setProperty("rsl.library",library.toString());
        copy(Path.of("library/official"),library.resolve("official"));
        for (String name : List.of("src","tests","lib","profiles","rsl.toml","rsl.lock")) {
            Path path = source.resolve(name);
            if (Files.isRegularFile(path)) Files.copy(path,project.resolve(name));
            else if (Files.isDirectory(path)) copy(path,project.resolve(name));
        }
        var record = Json.read(verification);
        var fixed = record.getAsJsonObject("repaired");
        Path blueprint = Path.of(fixed.get("blueprint").getAsString());
        Path report = Path.of(fixed.get("report").getAsString());
        Path original = Path.of(record.getAsJsonObject("original").get("blueprint").getAsString());
        var expected = BlueprintIO.read(blueprint);
        check(expected.candidateId().equals(fixed.get("candidateId").getAsString()),"Repaired ID");
        Path input = work.resolve("input"), run = work.resolve("run");
        copy(blueprint.getParent(),input);
        copy(report.getParent(),run);
        Files.createDirectories(consumer.resolve("src"));
        copy(project.resolve("profiles"),consumer.resolve("profiles"));
        Files.writeString(consumer.resolve("rsl.toml"),"""
                [project]
                name = "review.consumer"
                entry = "consumer.Panel"
                [dependencies]
                "review/twin-fixed" = "0.1.0"
                """);
        Files.writeString(consumer.resolve("src/panel.rsl"),"""
                module consumer
                import demo.twin as kit
                machine Panel {
                    place kit.TwinDelay() as unit at (0,0,0)
                    expose unit.inA as inA
                    expose unit.outA as outA
                    expose unit.inB as inB
                    expose unit.outB as outB
                }
                """);
        try (var api = new RslApi()) {
            var save = api.execute("candidate_save",obj("project",project.toString(),"name",ID,"version",VERSION,
                    "blueprint",input.resolve("candidate.rsbp").toString(),"report",run.resolve("report.json").toString()));
            check(save.get("status").getAsString().equals("SAVED"),save);
            Path candidate = Path.of(save.get("path").getAsString());
            check(candidate.equals(library.resolve("candidates").resolve(ID).resolve(VERSION)),candidate);
            var hidden = search(api,project,false,0);
            var offered = search(api,project,true,24);
            check(hidden.isEmpty() && offered.size()==1 && search(api,project,true,23).isEmpty(),List.of(hidden,offered));
            var card = offered.get(0).getAsJsonObject();
            check(card.get("tier").getAsString().equals("candidates") && card.get("candidateId").equals(fixed.get("candidateId")),card);
            var status = card.getAsJsonArray("coverage").get(0).getAsJsonObject();
            check(status.get("status").equals(fixed.get("status")) && status.get("runId").equals(fixed.get("runId"))
                    && status.get("specId").equals(fixed.get("specId")) && status.get("profileId").getAsString().equals(expected.profileId()),status);
            String before;
            try {
                api.execute("lock_preview",obj("project",consumer.toString()));
                throw new AssertionError("Unpromoted package resolved");
            } catch (IOException e) {
                before = e.getMessage();
                check(before.contains("Missing local dependency") && before.contains(ID),before);
            }
            var promote = api.execute("library_promote",obj("project",project.toString(),"id",ID,"version",VERSION));
            check(promote.get("status").getAsString().equals("PROMOTED"),promote);
            Path personal = Path.of(promote.get("path").getAsString());
            check(personal.equals(library.resolve("personal").resolve(ID).resolve(VERSION)),personal);
            var visible = search(api,project,false,24);
            check(visible.size()==1 && visible.get(0).getAsJsonObject().get("tier").getAsString().equals("personal"),visible);
            check(Files.mismatch(source.resolve("src/twin.rsl"),project.resolve("src/twin.rsl"))==-1,"Original source changed");
            String edited = Json.read(input.resolve("edits.json")).get("src/twin.rsl").getAsString();
            check(edited.equals(Files.readString(candidate.resolve("src/twin.rsl"))),"Candidate lost edits");
            check(edited.replace("machine TwinDelay","pub machine TwinDelay").equals(Files.readString(personal.resolve("src/twin.rsl"))),
                    "Only the selected declaration should be exported");
            var retained = new ArrayList<String>();
            for (String name : List.of("candidate.rsbp","profile.json","scenario.json","patch.json","repair.json","report.json","observations.json")) {
                Path upstream = (Set.of("report.json","observations.json").contains(name) ? report : blueprint).resolveSibling(name);
                check(Files.mismatch(upstream,candidate.resolve(name))==-1 && Files.mismatch(upstream,personal.resolve(name))==-1,name);
                retained.add(name);
            }
            var replay = api.execute("sim_run",obj("blueprint",personal.resolve("candidate.rsbp").toString(),
                    "report",personal.resolve("report.json").toString(),"spec",personal.resolve("scenario.json").toString()));
            var archived = Json.read(report);
            var evaluated = JsonParser.parseString(Json.GSON.toJson(replay)).getAsJsonObject();
            var oldEnv = archived.remove("environment").getAsJsonObject();
            var newEnv = evaluated.remove("environment").getAsJsonObject();
            check(evaluated.equals(archived),"Report changed outside environment");
            var envChanges = new TreeSet<>(oldEnv.keySet());
            envChanges.addAll(newEnv.keySet());
            envChanges.removeIf(k -> Objects.equals(oldEnv.get(k),newEnv.get(k)));
            check(Set.of("site","assumptions").containsAll(envChanges),envChanges);
            if (envChanges.contains("site")) check(newEnv.get("site").equals(Json.read(personal.resolve("observations.json")).get("site")),
                    "New site information must come from original observations");
            if (envChanges.contains("assumptions")) check(oldEnv.getAsJsonArray("assumptions").isEmpty() &&
                    newEnv.getAsJsonObject("assumptions").isEmpty(),"Different assumptions");
            var patch = Json.read(personal.resolve("patch.json"));
            var diff = api.execute("design_diff",obj("parent",original.toString(),"child",personal.resolve("candidate.rsbp").toString()));
            check(diff.get("changes").equals(record.get("diff")) && diff.get("changes").equals(patch.get("physicalChanges")),diff);
            var lock = api.execute("lock_update",obj("project",consumer.toString()));
            var packages = lock.getAsJsonObject("packages");
            check(packages.getAsJsonObject(ID).get("source").getAsString().equals("personal")
                    && packages.getAsJsonObject("rsl/std").get("source").getAsString().equals("official"),lock);
            var build = api.execute("design_compile",obj("project",consumer.toString()));
            check(build.get("status").getAsString().equals("STATIC_OK"),build);
            var difference = api.execute("design_diff",obj("parent",blueprint.toString(),"child",build.get("blueprint")));
            var reused = BlueprintIO.read(Path.of(build.get("blueprint").getAsString()));
            check(difference.getAsJsonArray("changes").isEmpty() && ports(expected).equals(ports(reused)),difference);
            var result = obj("status","PASS","operation","candidate_save -> library_promote -> lock_update -> design_compile",
                    "package",ID,"version",VERSION,"defaultHitsBefore",hidden.size(),"includeCandidatesHits",offered.size(),
                    "maxVolume23Hits",0,"maxVolume24Hits",offered.size(),"resolutionBefore",before,
                    "defaultHitsAfter",visible.size(),"tierAfter","personal","originalSourceUnchanged",true,
                    "candidateSourceEqualsRepairedSource",true,"byteIdenticalInBothTiers",retained,
                    "savedCandidateId",expected.candidateId(),"parentCandidateId",patch.get("parentCandidateId"),
                    "savedDesignId",expected.designId(),"nativeReportReevaluated",status,
                    "changedEnvironmentFieldsOnReevaluation",envChanges,"allOtherReportFieldsEqual",true,
                    "edges",replay.get("observedEdges"),"sourceChanges",patch.get("changes"),"physicalChanges",diff.get("changes"),
                    "consumer",obj("candidateId",reused.candidateId(),"designId",reused.designId(),
                            "entry",build.get("entry"),"status",build.get("status"),"cells",reused.cells().size(),
                            "samePortTypesAndGeometry",true,"physicalChanges",difference.get("changes")));
            Json.write(work.resolve("verification.json"),result);
            Json.write(work.resolve("promotion.json"),Json.read(personal.resolve("promotion.json")));
            Json.write(work.resolve("card.json"),card);
            System.out.println(Json.PRETTY.toJson(result));
        }
    }
}
