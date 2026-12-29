import dev.rsl.core.*;
import dev.rsl.profile.*;
import java.nio.file.*;
import java.util.*;

public class PowerControl {
    public static void main(String[] args) throws Exception {
        var profile = TargetProfile.read(Path.of(args[0]));
        var out = Files.createDirectories(Path.of(args[1]));
        Files.copy(Path.of(args[0]),out.resolve("profile.json"));
        var cells = new ArrayList<Blueprint.Cell>();
        var ports = new ArrayList<Blueprint.Port>();
        var source = new Blueprint.Source("PowerControl.java",1,1,0,1,"Calibration","power control", List.of());
        var origin = Map.of("block",source);
        var probes = new ArrayList<Object>();
        for (var name : List.of("strength","feedback","digital","bit","turned")) {
            int z = ports.size() * 3;
            var p = new Pos(0,1,z);
            String type = switch(name){ case "digital"->"Signal<Bool>"; case "bit"->"Signal<Bit>"; default->"Signal<Power>";};
            String face = name.equals("turned") ? "-Z" : "-X";
            cells.add(new Blueprint.Cell("main", p.add(0,-1,0), "minecraft:stone", Map.of(),name,origin));
            cells.add(new Blueprint.Cell("main", p, "minecraft:redstone_wire", Map.of(),name,origin));
            ports.add(new Blueprint.Port(name,"input",type,"main",p,face,name));
            probes.add(Json.obj("part","main","pos",p.add(Pos.dir(face))));
            probes.add(Json.obj("part","main","pos",p));
            if(name.equals("strength")){
                cells.add(new Blueprint.Cell("main",p.add(1,-1,0),"minecraft:stone",Map.of(),name,origin));
                cells.add(new Blueprint.Cell("main",p.add(1,0,0),"minecraft:redstone_wire",Map.of(),name,origin));
                ports.add(new Blueprint.Port("weaker","output",type,"main",p.add(1,0,0),"+X",name));
            } else if(name.equals("feedback")){
                cells.add(new Blueprint.Cell("main",p.add(1,0,0),"minecraft:redstone_block",Map.of(),name,origin));
            }
        }
        var max = new Pos(1,1,15);
        var part = new Blueprint.Part("main","minecraft:overworld",Pos.ZERO,Pos.ZERO,max,Pos.ZERO,max);
        var meta = Json.obj();
        Semantics.stamp(meta);
        var bp = new Blueprint(Json.id("candidate"),Json.id("design"),profile.id(),"PowerControl",
                List.of(part),cells,ports,List.of(),List.of(),meta);
        BlueprintIO.write(out.resolve("candidate.rsbp"),bp);
        var actions = new ArrayList<Scenario.Action>();
        for(String name:List.of("strength","turned","feedback","digital","bit"))
            actions.add(new Scenario.Action(0,"drive",name,Json.obj("value",switch(name){case "digital","bit"->15;default->7;}),source));
        for (int i=0;i<16;i++) {
            actions.add(new Scenario.Action(i+1,"drive","strength",Json.obj("value",i),source));
            actions.add(new Scenario.Action(i+1,"drive","turned",Json.obj("value",15-i),source));
        }
        actions.add(new Scenario.Action(17,"drive","strength",Json.obj("value",7),source));
        for(String name:List.of("digital","bit"))
            actions.add(new Scenario.Action(17,"drive",name,Json.obj("value",0),source));
        for(int value:List.of(2,11,0,15,7))
            actions.add(new Scenario.Action(47,"drive","strength",Json.obj("value",value),source));
        var trials = List.of(new Scenario.Trial("sweep",4,48,actions,List.of()),
                new Scenario.Trial("reset",4,48,actions,List.of()),
                new Scenario.Trial("cleanup",0,2,List.of(),List.of()),
                new Scenario.Trial("unconnected",0,2,List.of(),List.of()));
        var cleanup = List.of(new Scenario.Action(0,"drive","strength",Json.obj("value",7),source),
                new Scenario.Action(1,"drive","strength",Json.obj("value",0),source));
        var deps = meta.deepCopy();
        deps.addProperty("profileId",profile.id());
        deps.addProperty("minecraft",profile.minecraft());
        deps.addProperty("loader",profile.loader());
        deps.add("portTypes",Json.GSON.toJsonTree(ports.stream().map(Scenario::describe).toList()));
        var plan = new Scenario(Json.id("spec"),"Pulse","PowerControl","Lab",Map.of("main",new Pos(0,80,0)),
                Json.obj("chunks","loaded","probes",probes,
                        "teardown",Json.obj("cleanup",Json.obj("duration",1,"actions",cleanup))),trials,deps);
        plan.requireCompatible(bp);
        Json.write(out.resolve("scenario.json"),plan);
    }
}
