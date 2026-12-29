package dev.rsl.engine;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.profile.ProfileExporter;
import dev.rsl.profile.TargetProfile;
import dev.rsl.profile.ProfileComparison;
import net.minecraft.server.level.ServerLevel;
import java.io.IOException;
import java.nio.file.Path;

/** Compare the compiled catalog with the active server, after this experiment applies its world rules. */
final class ProfileCheck {
    private ProfileCheck() {}

    static JsonObject verify(TargetProfile compiled,ServerLevel world,Blueprint candidate,Scenario scenario,Path out) throws IOException {
        var live=ProfileExporter.capture(world);
        var result=ProfileComparison.compare(compiled,live,candidate,scenario);
        var conflicts=result.getAsJsonArray("conflicts");
        Json.write(out.resolve("profile-check.json"),result);
        if (!conflicts.isEmpty()) {
            live.write(out.resolve("active-profile.json"));
            throw new IOException("RECOMPILE_REQUIRED "+conflicts);
        }
        return result;
    }
}
