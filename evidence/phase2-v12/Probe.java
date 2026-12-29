import com.google.gson.*;
import dev.rsl.compiler.*;
import dev.rsl.core.*;
import dev.rsl.profile.*;
import dev.rsl.project.*;
import dev.rsl.route.*;
import java.nio.file.*;
import java.util.*;

class Probe {
    static Path root;
    static boolean equivalent(Blueprint a,Blueprint b){
        return a.designId().equals(b.designId()) && a.parts().equals(b.parts()) && a.ports().equals(b.ports())&&
            a.entities().equals(b.entities()) && a.blockEntities().equals(b.blockEntities()) && a.cells().equals(b.cells()) &&
            Objects.equals(a.metadata().get("obligations"),b.metadata().get("obligations")) &&
            Objects.equals(a.metadata().get("traceData"),b.metadata().get("traceData"));
    }
    static JsonObject saved(String filename,JsonObject row) throws Exception{
        if(filename!=null){
            var file=root.resolve(filename+".json");
            Json.write(file,row);
            return Json.read(file);
        }
        return JsonParser.parseString(Json.GSON.toJson(row)).getAsJsonObject();
    }
    public static void main(String[] args) throws Exception {
        var kit=Path.of(args[0]).toAbsolutePath().normalize();
        root=Files.createDirectories(Path.of(args[1]));
        var profile=TargetProfile.read(kit.resolve("examples/twin/profiles/lab-fabric.json"));
        var details=new ArrayList<String>();
        try (var examples=Files.list(kit.resolve("examples"))) {
            examples.sorted().filter(p->Files.isRegularFile(p.resolve("rsl.toml")))
                    .forEach(p->details.add(p.getFileName().toString()));
        }
        details.add("logic:Counter");
        for(String detail:details) {
            String example=detail.split(":")[0];
            var project=Project.open(kit.resolve("examples").resolve(example));
            String entry=detail.contains(":")?detail.split(":")[1]:project.entry();
            var compiler=new RslCompiler(project.sources(entry),profile,project.lock(),project.writePolicy(),project.editableParameters());
            var clock=System.nanoTime();
            var output=compiler.compile(entry);
            var original=output.blueprint();
            System.out.printf("%s compiled %d in %.2f ms%n",entry,original.cells().size(),(System.nanoTime()-clock)/1e6);
            var ir=compiler.pause(entry,Map.of(),new WorkBudget(),Map.of(),"structure");
            for(String stage:List.of("structure","logic","layout","physical")){
                ir=RslCompiler.resume(saved(null,ir),stage,new WorkBudget());
                var expected=output.ir().get(stage);
                if(!expected.get("instances").equals(ir.get("instances")))throw new AssertionError("instance mismatch: "+stage);
                if(!expected.get("operations").equals(ir.get("operations")))throw new AssertionError("operation mismatch: "+stage);
                if(!expected.get("networks").equals(ir.get("networks")))throw new AssertionError("network mismatch: "+stage);
                if(!expected.get("budget").equals(ir.get("budget")))System.out.println("budget mismatch: "+stage+" "+ir.get("budget")+" expected "+expected.get("budget"));
                if(stage.equals("structure") && ir.has("cells"))throw new AssertionError("eager");
            }
            var actual=RslCompiler.materialize(saved(null,ir));
            if(!equivalent(original,actual)){
                Json.write(root.resolve(example+"-expected.json"),original);
                Json.write(root.resolve(example+"-actual.json"),actual);
                throw new IllegalStateException("physical mismatch");
            }
            var path=root.resolve(example+"-"+original.candidateId()+".rsbp");
            BlueprintIO.write(path,actual);
            if(!BlueprintIO.read(path).equals(actual))throw new IllegalStateException("archive mismatch");
            System.out.printf("OK %s  %d  parts=%d, ports=%d, initial=%d, entities=%d%n",entry,actual.cells().size(),actual.parts().size(),actual.ports().size(),actual.blockEntities().size(),actual.entities().size());
        }
    }
}
