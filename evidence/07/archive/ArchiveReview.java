import com.google.gson.*;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.core.Blueprint.*;
import dev.rsl.exchange.StructureExchange;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Run from the checkout with JDK 25. Scratch projects use a private library. */
public class ArchiveReview {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static boolean sameMachine(Blueprint a, Blueprint b) {
        return a.profileId().equals(b.profileId()) && a.parts().equals(b.parts()) && a.ports().equals(b.ports())
                && a.cells().equals(b.cells()) && a.entities().equals(b.entities()) && a.blockEntities().equals(b.blockEntities());
    }

    private static void write(Path p, String s) throws IOException {
        Files.createDirectories(p.getParent());
        Files.writeString(p, s);
    }

    private static Map<Pos,String> physical(Blueprint bp) {
        var cells = new TreeMap<Pos,String>();
        for (Cell c : bp.cells()) {
            if (c.block().equals(Blueprint.RESERVED)) continue;
            String old = cells.put(c.pos(), c.block() + new TreeMap<>(c.state()));
            check(old == null,"Unintended overlap at " + c.pos());
        }
        return cells;
    }

    private static JsonObject formats(Path evidence, Path output) throws IOException {
        var bp = BlueprintIO.read(evidence.resolve("candidate.rsbp"));
        var result = obj("candidateId",bp.candidateId(),"cells",bp.cells().size());
        for (String format : List.of("nbt","litematic")) {
            Path dest = output.resolve(evidence.getFileName() + "." + format);
            var export = StructureExchange.write(dest,bp);
            var part = bp.parts().getFirst();
            Pos offset = format.equals("nbt") ? part.min() : Pos.ZERO;
            var read = StructureExchange.read(dest,bp.profileId(),part.dimension(),offset);
            var after = read.blueprint();
            check(physical(bp).equals(physical(after)), "State mismatch in " + dest);
            check(after.ports().isEmpty() && !export.report().getAsJsonArray("losses").isEmpty(),"loss reporting");
            for (var tile : bp.blockEntities()) {
                check(after.blockEntities().stream().anyMatch(a -> a.get("pos").equals(tile.get("pos"))
                        && a.get("inventory").equals(tile.get("inventory"))), "Inventory mismatch");
            }
            result.add(format,obj("file",dest.getFileName().toString(),"regions",after.parts().size(),
                    "checkedInventoryCount",bp.blockEntities().size(),"stateDifferences",0,
                    "formatVersion",read.report().get("formatVersion"),"dataVersion",read.report().get("dataVersion"),
                    "losses",export.report().get("losses")));
        }
        return result;
    }

    private static void localPackage(Path p, String id, String version, String dependencies, String src) throws IOException {
        Path base = p.resolve("lib").resolve(id).resolve(version);
        write(base.resolve("rsl.toml"),"[package]\nname = \"" + id + "\"\nversion = \"" + version +
                "\"\n[dependencies]\n" + dependencies);
        write(base.resolve("src/part.rsl"),src);
    }

    private static JsonObject versions(Path p, TargetProfile profile) throws IOException {
        String head = "[project]\nname = \"sample\"\nentry = \"sample.Panel\"\n[dependencies]\n";
        Path manifest = p.resolve("rsl.toml");
        write(manifest,head);
        check(Project.open(p).sources().isEmpty() && !Files.exists(p.resolve("rsl.lock")),"open wrote a lock");
        var one = "\"stone/tile\" = \"1.0.0\"\n";
        var two = "\"stone/tile\" = \"2.0.0\"\n";
        var outer = "\"stone/panel\" = \"1.0.0\"\n";
        localPackage(p,"stone/tile","1.0.0","","module tiles\npub structure Tile { self[0,0,0] = mc.stone }\n");
        localPackage(p,"stone/tile","2.0.0","","module tiles\npub structure Tile { self[0,0,0] = mc.glass }\n");
        localPackage(p,"stone/panel","1.0.0",two,"module panel\n");
        write(manifest,head + one + outer);
        String conflict;
        try { Project.open(p); throw new AssertionError("Two versions selected silently"); }
        catch (IOException e) { conflict = e.getMessage(); }
        check(conflict.contains("sample -> stone/tile@1") && conflict.contains("stone/panel@1.0.0 -> stone/tile@2"),conflict);
        write(manifest,head + one);
        String before = Project.updateLock(p).lock();
        write(manifest,head + two);
        var preview = Project.previewUpdate(p);
        check(before.equals(Files.readString(p.resolve("rsl.lock"))),"Preview changed the lock");
        try { Project.open(p); throw new AssertionError("Silent version change"); }
        catch (IOException e) { check(e.getMessage().contains("Locked"),e.getMessage()); }
        Project.updateLock(p);
        write(manifest,head + "old = { package = \"stone/tile\", version = \"1.0.0\" }\n" + outer);
        write(p.resolve("src/panel.rsl"),"""
                module sample
                import old.tiles as first
                import tiles as second
                machine Panel {
                    place first.Tile() as a at (0,0,0)
                    place second.Tile() as b at (1,0,0)
                }
                """);
        var alias = Project.updateLock(p);
        var panel = new RslCompiler(alias.sources(),profile,alias.lock()).compile(alias.entry()).blueprint();
        var materials = panel.cells().stream().map(Cell::block).toList();
        check(materials.equals(List.of("minecraft:stone","minecraft:glass")),materials.toString());
        return obj("conflictPaths",conflict,"preview",preview,"aliasedMaterials",materials);
    }

    private static JsonObject library(Project imported) throws IOException {
        var library = new Library(imported);
        var filtered = library.search("延迟",obj("maxVolume",10,"interfaces",List.of("Signal<Bool>")),false);
        check(filtered.size()==1 && filtered.get(0).getAsJsonObject().get("name").getAsString().equals("Lane"),
                "Hard filters and alias query");
        var compare = library.compare(List.of("Lane","TwinDelay"));
        check(compare.size()==2,"comparison");
        String id = "local/next", version = "1.0.0";
        library.saveCandidate(obj("id",id,"name","NextTile","version",version,"entry","next.Tile",
                "origin","isolated review","coverage",List.of("FAIL","PASS")),
                Map.of("src/tile.rsl","module next\npub structure Tile { self[0,0,0] = mc.glass }\n"));
        int before = library.search("NextTile",null,false).size();
        check(before==0 && library.search("NextTile",null,true).size()==1,"Candidate visible in default catalog");
        Path toml = imported.root().resolve("rsl.toml");
        Files.writeString(toml,"\n\"local/next\" = \"1.0.0\"\n",StandardOpenOption.APPEND);
        try { Project.previewUpdate(imported.root()); throw new AssertionError("Unpromoted package resolved"); }
        catch (IOException e) { check(e.getMessage().contains("local/next"),e.getMessage()); }
        Path promoted = library.promote(id,version);
        int after = library.search("NextTile",null,false).size();
        check(after==1 && Project.updateLock(imported.root()).sources().size()==3,"Promoted package missing");
        return obj("filter",filtered,"comparison",compare,"defaultHitsBefore",before,"defaultHitsAfter",after,
                "promotion",Json.read(promoted.resolve("promotion.json")));
    }

    public static void main(String[] args) throws Exception {
        Path output = Files.createDirectories(Path.of(args[0]));
        Path scratch = Files.createTempDirectory(Files.createDirectories(Path.of(".lab/archive-dev")),"offline-");
        Path base = Path.of("evidence/02/twin");
        var project = Project.open(Path.of("examples/twin/src/twin.rsl"));
        var original = BlueprintIO.read(base.resolve("candidate.rsbp"));
        var spec = Json.read(base.resolve("scenario.json"),Scenario.class);
        var sourceCompiler = new RslCompiler(project.sources(), TargetProfile.read(project.profilePath()), project.lock());
        var sourceBlueprint = sourceCompiler.compile(project.entry()).blueprint();
        var sourceSpec = sourceCompiler.scenario(spec.name(),sourceBlueprint);
        var result = obj("scope","local isolated import + static recompile","minecraft",project.minecraft());
        for (Path sample : List.of(base,Path.of("evidence/03/adder"),Path.of("evidence/03/counter"),Path.of("evidence/03/sorter")))
            result.add(sample.getFileName().toString(),formats(sample,output));
        Path zip = output.resolve("twin.rsproj");
        write(scratch.resolve("excluded/world/level.dat"),"fixture");
        write(scratch.resolve("excluded/config.json"),"{\"credentials\":\"fixture\"}");
        var selection = ProjectArchive.export(project,zip,base.resolve("candidate.rsbp"),base.resolve("scenario.json"),
                List.of(base.resolve("report.json"),base.resolve("observations.json"),scratch.resolve("excluded")));
        check(selection.getAsJsonArray("included").size()==2 && selection.getAsJsonArray("omitted").size()==2,"selection");
        var before = project.sources();
        System.setProperty("rsl.library",scratch.resolve("empty-library").toString());
        Path target = scratch.resolve("twin");
        var unpack = ProjectArchive.extract(zip,target);
        check(unpack.getAsJsonArray("missingDependencies").isEmpty() && unpack.getAsJsonArray("missingFiles").isEmpty(),"Missing files");
        var imported = Project.open(target);
        check(imported.sources().equals(before) && imported.lock().equals(project.lock()),"Source or lock changed");
        var saved = BlueprintIO.read(target.resolve(unpack.get("blueprint").getAsString()));
        check(saved.equals(original),"Selected candidate changed");
        var profile = TargetProfile.read(imported.profilePath());
        var compiler = new RslCompiler(imported.sources(),profile,imported.lock());
        var fresh = compiler.compile(imported.entry()).blueprint();
        var currentSpec = compiler.scenario(spec.name(),fresh);
        check(sameMachine(sourceBlueprint,fresh) && sourceBlueprint.designId().equals(fresh.designId()),
                "Recompilation changed after import");
        check(sourceSpec.equals(currentSpec),"Specification changed after import");
        check(spec.equals(Json.read(target.resolve(unpack.get("spec").getAsString()),Scenario.class)),"Frozen actions changed");
        check(sameMachine(saved,fresh),"Physical machine differs from the frozen candidate");
        check(spec.target().equals(currentSpec.target()) && spec.environment().equals(currentSpec.environment())
                && spec.mounts().equals(currentSpec.mounts()) && spec.conditions().equals(currentSpec.conditions())
                && spec.trials().equals(currentSpec.trials()),"Frozen test behavior differs from the current source");
        result.add("recompile",obj("sourceDesignId",sourceBlueprint.designId(),"importedDesignId",fresh.designId(),
                "sourceSpecId",sourceSpec.specId(),"importedSpecId",currentSpec.specId(),
                "frozenDesignId",saved.designId(),"frozenSpecId",spec.specId(),
                "sameDesignIdAsFrozen",saved.designId().equals(fresh.designId()),
                "sameSpecIdAsFrozen",spec.specId().equals(currentSpec.specId()),
                "sameMachineAndTestActions",true));
        result.add("offline",unpack);
        result.add("versions",versions(scratch.resolve("versions"),profile));
        result.add("catalog",library(imported));
        result.addProperty("status","PASS");
        Json.write(output.resolve("archive-check.json"),result);
        System.out.println("PASS " + original.candidateId() + " " + result.get("recompile"));
    }
}
