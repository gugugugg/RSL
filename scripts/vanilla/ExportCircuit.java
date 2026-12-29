import dev.rsl.core.Blueprint;
import dev.rsl.core.BlueprintIO;
import dev.rsl.core.Json;
import java.nio.file.Path;
import java.util.LinkedHashMap;

/** Runs in the compiler JVM. Only positions, vanilla materials and port labels cross to the test JVM. */
public final class ExportCircuit {
    public static void main(String[] args) throws Exception {
        Path run = Path.of(args[0]);
        var circuits = new LinkedHashMap<String, Object>();
        for (String label : new String[]{"adder", "counter"}) {
            Blueprint bp = BlueprintIO.read(run.resolve(label + ".rsbp"));
            if (bp.parts().size() != 1 || !bp.parts().getFirst().dimension().equals("minecraft:overworld")
                    || !bp.entities().isEmpty() || !bp.blockEntities().isEmpty())
                throw new IllegalArgumentException("Expected a single Overworld circuit without inventory or entity data");
            var cells = bp.cells().stream().filter(Blueprint.Cell::material).map(c ->
                    Json.obj("pos", c.pos(), "block", c.block(), "state", c.state())).toList();
            var ports = new LinkedHashMap<String, Object>();
            for (var p : bp.ports()) ports.put(p.name(),
                    Json.obj("pos", p.pos(), "outside", p.outside(), "direction", p.direction()));
            circuits.put(label, Json.obj("candidateId", bp.candidateId(), "designId", bp.designId(),
                    "name", bp.name(), "cells", cells, "ports", ports));
        }
        Json.write(run.resolve("circuits.json"), circuits);
    }
}
