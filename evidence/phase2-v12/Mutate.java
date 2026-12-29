import dev.rsl.profile.TargetProfile;
import java.nio.file.*;
public class Mutate {
 public static void main(String[] args)throws Exception {
   for(String k: new String[]{"settings","pack","used","unused","missing","place"}) {
    var p=new com.google.gson.Gson().fromJson(com.google.gson.JsonParser.parseString(Files.readString(Path.of(args[0]))).getAsJsonObject().get("catalog"),TargetProfile.Catalog.class);
    switch (k) {
     case "settings" -> p.configuration().put("maxChainedNeighborUpdates","1");
     case "pack" -> p.packs().remove("redstone_experiments");
     case "used" -> p.blocks().get("minecraft:repeater").defaults().put("delay","3");
     case "unused" -> p.blocks().get("minecraft:acacia_button").defaults().put("powered","true");
     case "missing" -> p.blocks().remove("minecraft:repeater");
     case "place" -> p.items().get("minecraft:stone").components().put("minecraft:max_stack_size",new com.google.gson.JsonPrimitive(16));
    }
    TargetProfile.write(Path.of(args[1]).resolve(k+".json"),p);
   }
 }
}

