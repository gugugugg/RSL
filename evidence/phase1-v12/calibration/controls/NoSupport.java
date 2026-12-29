import dev.rsl.core.*;
import dev.rsl.profile.TargetProfile;
import java.nio.file.*;
import java.util.List;
import java.util.Map;

/** The planned source would hide the missing support if the runner attached it too early. */
public class NoSupport {
    public static void main(String[] args) throws Exception {
        var target = TargetProfile.read(Path.of(args[0]));
        var out = Files.createDirectories(Path.of(args[1]));
        Files.copy(Path.of(args[0]), out.resolve("profile.json"));
        String layout = "minecraft:redstone_wire";
        Files.writeString(out.resolve("material.txt"), layout + "\n");
        var source = new Blueprint.Source("material.txt", 1, 1, 0, layout.length(),
                "unsupported", "missing support", List.of());
        var wire = new Pos(0, 1, 0);
        var part = new Blueprint.Part("main", "minecraft:overworld", Pos.ZERO, Pos.ZERO, wire, Pos.ZERO, wire);
        var cell = new Blueprint.Cell("main", wire, layout, Map.of(), "unsupported", Map.of("block", source));
        var contact = new Blueprint.Port("input", "input", "Signal<Power>", "main", wire, "-Y", "unsupported");
        var meta = Json.obj();
        Semantics.stamp(meta);
        var candidate = new Blueprint(Json.id("candidate"), Json.id("design"), target.id(), "NoSupport",
                List.of(part), List.of(cell), List.of(contact), List.of(), List.of(), meta);
        BlueprintIO.write(out.resolve("candidate.rsbp"), candidate);
        var action = new Scenario.Action(0, "drive", "input", Json.obj("value", 7), source);
        var trial = new Scenario.Trial("unsupported", 0, 2, List.of(action), List.of());
        var deps = meta.deepCopy();
        deps.addProperty("profileId", target.id());
        deps.addProperty("minecraft", target.minecraft());
        deps.addProperty("loader", target.loader());
        deps.add("portTypes", Json.GSON.toJsonTree(List.of(Scenario.describe(contact))));
        var plan = new Scenario(Json.id("spec"), "NoSupport", candidate.name(), "Lab",
                Map.of("main", new Pos(0, 80, 0)), Json.obj("chunks", "loaded"), List.of(trial), deps);
        plan.requireCompatible(candidate);
        Json.write(out.resolve("scenario.json"), plan);
    }
}
