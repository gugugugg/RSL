import dev.rsl.tools.RslApi;
import dev.rsl.core.Json;
import java.nio.file.Path;

/** One synchronous Java SDK call, in a JVM independent of the CLI and MCP process. */
public class CallPublic {
    public static void main(String[] args) throws Exception {
        try (var api=new RslApi()) {
            var result=api.execute(args[0],Json.read(Path.of(args[1])));
            var output=new java.io.PrintWriter(new java.io.OutputStreamWriter(System.out,java.nio.charset.StandardCharsets.UTF_8),true);
            output.println(Json.GSON.toJson(result));
        }
    }
}
