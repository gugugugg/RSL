import com.google.gson.JsonParser;
import dev.rsl.core.Json;
import dev.rsl.profile.TargetProfile;
import java.nio.file.*;

/** Produce independent catalogs with valid profile IDs without touching the reference export. */
public final class Variants {
    public static void main(String[] args) throws Exception {
        Path base=Path.of(args[0]),folder=Path.of(args[1]);
        var profile=TargetProfile.read(base);
        for (String trial:new String[]{"used","unused","both"}) {
            var catalog=JsonParser.parseString(Files.readString(base)).getAsJsonObject().getAsJsonObject("catalog");
            var blocks=catalog.getAsJsonObject("blocks");
            if (!trial.equals("unused"))
                change(blocks.getAsJsonObject("minecraft:repeater").getAsJsonObject("properties").getAsJsonArray("delay"),"4");
            if (!trial.equals("used"))
                change(blocks.getAsJsonObject("minecraft:oak_log").getAsJsonObject("properties").getAsJsonArray("axis"),"x");
            Path target=folder.resolve(trial+".json");
            var changed=TargetProfile.write(target,Json.GSON.fromJson(catalog,TargetProfile.Catalog.class));
            if (changed.id().equals(profile.id()) || !changed.id().equals(TargetProfile.read(target).id()))
                throw new AssertionError("profile round trip");
            System.out.println(trial+" "+changed.id());
        }
    }
    private static void change(com.google.gson.JsonArray values,String expected) {
        if (!values.remove(new com.google.gson.JsonPrimitive(expected))) throw new AssertionError(expected);
    }
}
