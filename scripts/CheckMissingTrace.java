import dev.rsl.core.*;
import dev.rsl.sim.Judge;
import java.nio.file.Path;

/** Evaluate a deliberately incomplete observation without publishing it as a sealed run. */
public class CheckMissingTrace {
    public static void main(String[] args) throws Exception {
        Path source = Path.of(args[0]);
        Scenario plan = Json.read(source.resolve("scenario.json"), Scenario.class);
        try (var scope = Semantics.use(Semantics.revision(plan.dependencies()))) {
            var candidate = BlueprintIO.read(source.resolve("candidate.rsbp"));
            var observed = Json.read(Path.of(args[1]));
            var result = new Judge(candidate, plan, observed).evaluate();
            System.out.write(Json.GSON.toJson(result).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }
}
