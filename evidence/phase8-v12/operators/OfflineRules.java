import java.nio.file.Path;
import dev.rsl.core.Json;
import dev.rsl.profile.TargetProfile;

/** Negative control. The target catalog is a disposable offline copy. */
class OfflineRules {
    public static void main(String[] args) throws Exception {
        var data = Json.read(Path.of(args[0])).getAsJsonObject("catalog");
        data.getAsJsonObject("blocks").getAsJsonObject("minecraft:redstone_wire")
                .getAsJsonObject("rules").addProperty("support","UNSUPPORTED");
        TargetProfile.write(Path.of(args[1]), Json.GSON.fromJson(data, TargetProfile.Catalog.class));
    }
}
