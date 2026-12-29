import dev.rsl.core.Json;
import dev.rsl.profile.TargetProfile;
import java.nio.file.Path;

/** Change one dimension in the work project's profile through the standard profile writer. */
public class ChangeHeight {
    public static void main(String[] args) throws Exception {
        var file=Path.of(args[0]);
        var catalog=Json.read(file).getAsJsonObject("catalog");
        var overworld=catalog.getAsJsonObject("dimensions").getAsJsonObject("minecraft:overworld");
        overworld.addProperty("height",overworld.get("height").getAsInt()+16);
        TargetProfile.write(file,Json.GSON.fromJson(catalog,TargetProfile.Catalog.class));
    }
}
