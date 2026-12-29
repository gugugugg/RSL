import com.google.gson.*;
import java.nio.file.*;
import dev.rsl.core.ValueProgram;
class ReviewValues {
 public static void main(String[] args) throws Exception {
  ValueProgram evaluator = new ValueProgram() {
   protected Object observation(JsonObject expr,int tick,String phase) {
    throw new IllegalStateException("unexpected observation "+expr);
   }
  };
  try (var files = Files.list(Path.of(args[0]))) {
   for(var d:files.sorted().toList()) {
    Path s=d.resolve("built/scenario.json");
    if (!Files.exists(s)) continue;
    var scenario=JsonParser.parseString(Files.readString(s)).getAsJsonObject();
    var check=scenario.getAsJsonArray("trials").get(0).getAsJsonObject().getAsJsonArray("checks").get(0).getAsJsonObject();
    var expression=check.getAsJsonObject("expression");
    try { System.out.println(d.getFileName()+" => "+evaluator.evaluate(expression,check.get("gt").getAsInt(),"post")); }
    catch(Exception ex) { System.out.println(d.getFileName()+" => "+ex); }
   }
  }
 }
}
