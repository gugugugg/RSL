import dev.rsl.core.*;
import dev.rsl.profile.*;
import java.nio.file.*;
import java.util.*;

/** Build an ordinary NativeRun fixture from the support rules added since the first export. */
public class SupportControl {
    public static void main(String[] args) throws Exception {
        var old = TargetProfile.read(Path.of(args[0]));
        var current = TargetProfile.read(Path.of(args[1]));
        var dest = Files.createDirectories(Path.of(args[2]));
        Files.copy(Path.of(args[1]), dest.resolve("profile.json"));
        var tested = new TreeSet<String>();
        for (var name : old.blocks()) {
            if (old.rule(name, "support") != TargetProfile.Rule.UNSUPPORTED) continue;
            if (current.rule(name, "support") == TargetProfile.Rule.UNSUPPORTED) continue;
            tested.add(name);
        }
        tested.add("minecraft:sand");
        var cells = new ArrayList<Blueprint.Cell>();
        var ports = new ArrayList<Blueprint.Port>();
        var probes = new ArrayList<Object>();
        var sources = new LinkedHashMap<String,Blueprint.Source>();
        var list = new StringBuilder();
        int i = 0;
        for (String name : tested) {
            String key = name.substring("minecraft:".length());
            int start = list.length();
            list.append(name).append('\n');
            var origin = new Blueprint.Source("materials.txt", i+1, 1, start, start+name.length(), key,
                    "neighbor removal", List.of(key));
            var local = new Pos((i%8)*4, 1, (i/8)*4);
            boolean stationary = current.rule(name,"support") == TargetProfile.Rule.STATIC;
            boolean fluid = current.blockInfo(name).support().equals("fluid");
            var state = current.block(name, fluid ? Map.of("level","3") : Map.of());
            cells.add(new Blueprint.Cell("main", local, name, state, key, Map.of("block",origin)));
            probes.add(Json.obj("part","main","pos",local));
            if (stationary) {
                ports.add(new Blueprint.Port(key, "input", "Signal<Bool>", "main", local, "-Y", key));
                sources.put(key,origin);
            }
            i++;
        }
        Files.writeString(dest.resolve("materials.txt"),list);
        var max = new Pos(28,1,((i-1)/8)*4);
        var part = new Blueprint.Part("main", "minecraft:overworld", Pos.ZERO, Pos.ZERO, max, Pos.ZERO, max);
        var meta = Json.obj();
        Semantics.stamp(meta);
        var bp = new Blueprint(Json.id("candidate"),Json.id("design"),current.id(),"SupportControl",
                List.of(part),cells,ports,List.of(),List.of(),meta);
        BlueprintIO.write(dest.resolve("candidate.rsbp"),bp);
        var actions = new ArrayList<Scenario.Action>();
        boolean idle = args.length > 3 && args[3].equals("idle");
        if (!idle) for(int gt : List.of(0,4)) for(var entry : sources.entrySet()) {
            actions.add(new Scenario.Action(gt,"drive",entry.getKey(),Json.obj("value",gt==0?15:0),entry.getValue()));
        }
        var trial = new Scenario.Trial(idle ? "idle" : "remove",0,32,actions,List.of());
        var deps = meta.deepCopy();
        deps.addProperty("profileId",current.id());
        deps.addProperty("minecraft",current.minecraft());
        deps.addProperty("loader",current.loader());
        deps.add("portTypes",Json.GSON.toJsonTree(ports.stream().map(Scenario::describe).toList()));
        var plan = new Scenario(Json.id("spec"),"Support","SupportControl","Lab",Map.of("main",new Pos(2,96,2)),
                Json.obj("chunks","loaded","probes",probes),List.of(trial),deps);
        plan.requireCompatible(bp);
        Json.write(dest.resolve("scenario.json"),plan);
        System.out.println("prepared " + i + " cells, " + actions.size() + " switch requests");
    }
}
