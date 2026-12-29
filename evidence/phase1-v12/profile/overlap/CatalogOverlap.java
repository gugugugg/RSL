import java.nio.file.*;
import java.util.*;
import dev.rsl.core.*;
import dev.rsl.profile.*;
public class CatalogOverlap {
 public static void main(String[] args) throws Exception {
  Path root=Path.of(args[0]),dir=root.resolve("sdk");
  var bp=BlueprintIO.read(dir.resolve("candidate.rsbp"));
  var plan=Json.read(dir.resolve("scenario.json"),Scenario.class);
  var prior=TargetProfile.read(dir.resolve("profile.json"));
  var old=Json.read(dir.resolve("profile.json")).getAsJsonObject("catalog");
  for(String tag:List.of("minecraft:stone","minecraft:oak_log")){
    var c=old.deepCopy();
    var registry=c.getAsJsonObject("tags").getAsJsonObject("minecraft:block");
    if(registry.has(tag))throw new IllegalStateException("Tag must be new");
    registry.add(tag,Json.GSON.toJsonTree(List.of("minecraft:oak_log")));
    var after=TargetProfile.write(root.resolve(tag.substring(10)+"_tag.json"),Json.GSON.fromJson(c,TargetProfile.Catalog.class));
    var result=ProfileComparison.compare(prior,after,bp,plan);
    Json.write(root.resolve(tag.substring(10)+"_verdict.json"),result);
    System.out.println(Json.GSON.toJson(result));
  }
 }
}
