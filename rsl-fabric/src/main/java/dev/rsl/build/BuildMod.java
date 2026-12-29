package dev.rsl.build;

import com.google.gson.JsonObject;
import net.minecraft.commands.arguments.StringArgument;
import dev.rsl.core.Json;
import dev.rsl.profile.ProfileExporter;
import dev.rsl.profile.TargetProfile;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Player commands and the in-game API share the same server-thread authorization path. */
public final class BuildMod implements ModInitializer {
    private static final Map<MinecraftServer, TargetProfile> profiles = new WeakHashMap<>();
    static final String HELP = "/rslbuild plan <file> <x> <y> <z> <creative|survival|assist> [up forward mirror]"
            + " [@anchor] [part=x,y,z/up/forward/mirror/@anchor ...] | status/next <id> | diff/materials/changes <id> [page]"
            + " | apply/resume/undo <id> <rev> [count] | settle <id> <rev> <seq> debit|place|confirm"
            + " | links <id> | watch <id> <rev> | verify <id> <rev> <startup|function> <step> <property|signal> <expected> [case] | library";

    @Override public void onInitialize() {
        ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, manager, success) -> profiles.remove(server));
        ServerLifecycleEvents.SERVER_STOPPED.register(profiles::remove);
        ServerLifecycleEvents.SERVER_STOPPING.register(GameBridge::stop);
        ServerLifecycleEvents.SERVER_STOPPING.register(Rehearsal::stop);
        ServerTickEvents.END_SERVER_TICK.register(Rehearsal::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(DeploymentLinks::stop);
        ServerTickEvents.END_SERVER_TICK.register(DeploymentLinks::tick);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> GameBridge.left(handler.player));
        ServerTickEvents.END_SERVER_TICK.register(SurvivalMining::tick);
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
                dispatcher.register(Commands.literal("rslbuild").executes(context -> {
                    context.getSource().sendSuccess(() -> Component.literal(HELP), false);
                    return 1;
                }).then(Commands.argument("operation", StringArgument.greedyString()).executes(context -> {
                    var player = context.getSource().getPlayerOrException();
                    var answer = execute(player, StringArgument.getString(context, "operation"));
                    var message = message(answer);
                    if (answer.has("error")) {
                        context.getSource().sendFailure(message);
                        return 0;
                    }
                    context.getSource().sendSuccess(() -> message, false);
                    return 1;
                }))));
    }

    static Component message(JsonObject response) {
        var text = response.deepCopy();
        for (String key : List.of("steps", "diff", "diagnostics","outline","changes")) {
            var rows=text.remove(key);
            if (rows!=null && rows.isJsonArray()) text.addProperty(key+"Count",rows.getAsJsonArray().size());
        }
        if (text.has("overview")) text.getAsJsonObject("overview").remove("instancePlacements");
        if(text.has("delivery")) {
            for(var key:List.of("materials","migrations","entities","initialLoad","issues")) {
                if(!text.has(key))continue;
                var rows=text.getAsJsonArray(key);
                text.addProperty(key+"Count",rows.size());
                while(rows.size()>3)rows.remove(rows.size()-1);
            }
            text.remove("raw");
        }
        return Component.literal("[RSL] " + text);
    }

    static TargetProfile profile(net.minecraft.server.level.ServerLevel level) throws IOException {
        var server=level.getServer();
        var profile=profiles.get(server);
        if (profile==null || !profile.configuration().equals(ProfileExporter.configuration(level))) {
            Path root=server.getWorldPath(LevelResource.ROOT).resolve("rsl/build");
            var file=root.resolve("profile.json");
            profile=ProfileExporter.export(level,file);
            var archive=Files.createDirectories(root.resolve("profiles")).resolve(profile.id()+".json");
            if (!Files.exists(archive)) Files.copy(file,archive);
            profiles.put(server,profile);
        }
        return profile;
    }

    public static JsonObject execute(ServerPlayer player, String command) {
        return execute(player,command,null);
    }

    static JsonObject execute(ServerPlayer player, String command, String candidate) {
        return execute(player,command,candidate,null);
    }
    static JsonObject execute(ServerPlayer player,String command,String candidate,JsonObject mounts) {
        var server = player.level().getServer();
        if (!server.isSameThread()) return Json.obj("status","WRONG_THREAD","error","Run on the server thread");
        try {
            var root = server.getWorldPath(LevelResource.ROOT).resolve("rsl/build");
            var library = FabricLoader.getInstance().getConfigDir().resolve("rsl");
            var args = command.trim().split("\\s+");
            if ("connect".equals(args[0]) || "disconnect".equals(args[0]))
                return GameBridge.manage(player,root,args);
            if ("library".equals(args[0])) {
                try (var files = Files.list(Files.createDirectories(library))) {
                    return Json.obj("status", "LIBRARY", "files", files.map(p -> p.getFileName().toString())
                            .filter(n -> n.endsWith(".rsbp")).sorted().toList());
                }
            }
            return BuildSession.run(player, root, library, profile(player.level()), args, candidate,mounts);
        } catch (BuildPlan.Incompatible mismatch) {
            var response=mismatch.comparison.deepCopy();
            response.addProperty("error","请按现场档案另存并复验受影响的候选，或补齐原档案和语义修订");
            return response;
        } catch (BuildSession.Pause pause) {
            return Json.obj("status", pause.code, "error", pause.getMessage());
        } catch (IndexOutOfBoundsException malformed) {
            return Json.obj("status","ARGUMENTS","error",HELP);
        } catch (IOException | RuntimeException failure) {
            return Json.obj("status","ERROR","error",failure.toString());
        }
    }
}
