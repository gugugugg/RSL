import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import dev.rsl.sim.Judge;
import java.nio.file.Path;

/** Re-evaluate the recorded game samples with the distribution selected by the reader. */
public class Rejudge {
    private static void run(Path directory) throws Exception {
        var blueprint = BlueprintIO.read(directory.resolve("candidate.rsbp"));
        var spec = Json.read(directory.resolve("scenario.json"), Scenario.class);
        var observations = Json.read(directory.resolve("observations.json"));
        var verdict = new Judge(blueprint, spec, observations).evaluate();
        Json.write(directory.resolve("evaluated.json"), verdict);
        Json.write(directory.resolve("physical.json"), blueprint);
        System.out.println(directory.getFileName() + " " + verdict.get("status").getAsString());
    }
    public static void main(String[] args) throws Exception {
        for (String folder : args) run(Path.of(folder));
    }
}
