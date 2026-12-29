import dev.rsl.tools.RslApi;
import dev.rsl.core.Json;
import java.nio.file.Path;

public class Run {
    public static void main(String[] args) throws Exception {
        try (var api = new RslApi()) {
            var result = api.execute(args[0], Json.read(Path.of(args[1])));
            Json.write(Path.of(args[2]),result);
        }
    }
}
