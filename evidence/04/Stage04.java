import dev.rsl.core.*;
import dev.rsl.project.Project;
import dev.rsl.route.*;
import dev.rsl.tools.Compile;
import java.nio.file.*;
import java.util.*;

/** Reproducible, offline archive handoff. The server runs in an independent process. */
class Stage04 {
    private static Path results;
    private static final List<String> SCENES=List.of("array16","alternate16");
    public static void main(String[] args) throws Exception {
        results=Files.createDirectories(Path.of(args[0]));
        switch(args[1]) {
            case "compile" -> compile();
            case "repair" -> { for(String scene:SCENES) repair(scene); }
            case "compare" -> { for(String scene:SCENES) compare(scene); }
            default -> throw new IllegalArgumentException("Expected compile, repair or compare");
        }
    }
    private static Blueprint load(Path file) throws Exception {
        var bp=BlueprintIO.read(file);
        var review=Layout.recheck(bp);
        if(!review.valid())throw new IllegalStateException(review.detail());
        Json.write(file.resolveSibling("physical-check.json"),review);
        return bp;
    }
    private static void compile() throws Exception {
        var crossbar=Project.open(Path.of("examples/crossbar"));
        var cascade=Project.open(Path.of("examples/cascade"));
        var original=Compile.build(crossbar,null,null,Map.of(),results.resolve("crossbar"),Map.of(),null,null);
        var parent=load(original.path());
        for(String scene:SCENES) {
            RouteBlueprint.exportFixture(parent,scene,results.resolve("fixtures/"+scene));
        }
        var alt=Compile.build(crossbar,null,null,Map.of("margin",11),results.resolve("margin11"),Map.of(),null,null);
        var alternate=load(alt.path());
        if(alternate.cells().equals(parent.cells()))throw new IllegalStateException("Layout did not change");
        var direct=Compile.build(cascade,null,"CascadeTiming",Map.of(),results.resolve("cascade"),Map.of(),null,null);
        load(direct.path());
    }
    private static WorkBudget.Progress checkpoint(Blueprint bp) {
        return Json.GSON.fromJson(bp.metadata().getAsJsonObject("crossbar").get("work"),WorkBudget.Progress.class);
    }
    private static void repair(String scene) throws Exception {
        var base=results.resolve("crossbar/candidate.rsbp");
        var parent=BlueprintIO.read(base);
        var nativeRun=results.resolve(scene);
        Verify04.results=results;
        Verify04.inspect(scene,parent,scene.equals("array16")?"X0":"X4",false);
        var info=Json.read(nativeRun.resolve("summary.json"));
        var budget=new WorkBudget(checkpoint(parent));
        var child=RouteBlueprint.repair(parent,scene,nativeRun.resolve("feedback.tsv"),info.get("simulationTicks").getAsLong(),budget);
        var path=results.resolve("repairs/"+scene+"/candidate.rsbp");
        if(Files.exists(path))throw new FileAlreadyExistsException(path.toString());
        BlueprintIO.write(path,child,base);
        var read=load(path);
        if(!read.equals(child))throw new IllegalStateException("Archive read-back mismatch");
        RouteBlueprint.exportFixture(read,scene,results.resolve("fixtures/"+scene+"-repaired"));
        Json.write(path.resolveSibling("work.json"),budget.progress());
    }
    private static void compare(String scene) throws Exception {
        var parent=BlueprintIO.read(results.resolve("crossbar/candidate.rsbp"));
        var path=results.resolve("repairs/"+scene);
        var child=BlueprintIO.read(path.resolve("candidate.rsbp"));
        Verify04.results=results;
        Verify04.inspect(scene+"-repaired",child,scene.equals("array16")?"X0":"X4",true);
        var summary=Json.read(results.resolve(scene+"-repaired/summary.json"));
        if(!summary.get("result").getAsString().equals("PASS") || !child.candidateId().equals(summary.get("candidateId").getAsString()))
            throw new IllegalStateException("Wrong or failed child trial");
        var budget=new WorkBudget(Json.read(path.resolve("work.json"),WorkBudget.Progress.class));
        budget.tick(summary.get("simulationTicks").getAsLong());
        if(budget.used()!=summary.get("workAfterSimulation").getAsLong())throw new IllegalStateException("Budget mismatch");
        Json.write(path.resolve("through-retest.json"),budget.progress());
        var comparison=RouteBlueprint.compare(parent,child,scene,budget);
        if(!comparison.samePorts() || comparison.unchangedNets()!=15)throw new IllegalStateException("Changed acceptance conditions");
        Json.write(path.resolve("full-comparison.json"),comparison);
        System.out.println(comparison);
    }
}
