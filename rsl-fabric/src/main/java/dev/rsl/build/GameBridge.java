package dev.rsl.build;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.rsl.core.Json;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.build.BuildSession.require;

/** Sessions belong to a live player in one server and one dimension. All game access runs on the server thread. */
final class GameBridge {
    private record Grant(UUID sessionId, ServerPlayer player, String dimension, String scope, String placement,
                         int revision, String alias, Path file) {}
    private static final Map<MinecraftServer,GameBridge> bridges = new HashMap<>();
    private final MinecraftServer server;
    private final Map<UUID,Grant> sessions = new HashMap<>();
    private final ServerSocket socket;
    private static final ThreadLocal<Grant> active = new ThreadLocal<>();

    private GameBridge(MinecraftServer server) throws IOException {
        this.server = server;
        socket = new ServerSocket(0,0,InetAddress.getLoopbackAddress());
        Thread.startVirtualThread(this::serve);
    }

    static void stop(MinecraftServer server) {
        GameBridge bridge = bridges.remove(server);
        if (bridge == null) return;
        bridge.sessions.values().forEach(GameBridge::removeFile);
        bridge.sessions.clear();
        try { bridge.socket.close(); } catch (IOException ignored) {}
    }

    static void left(ServerPlayer player) {
        var bridge = bridges.get(player.level().getServer());
        if (bridge == null) return;
        bridge.sessions.values().removeIf(grant -> {
            if (grant.player != player) return false;
            removeFile(grant);
            return true;
        });
    }
    static void revoke(MinecraftServer server,String placement,UUID actor) {
        var b=bridges.get(server);
        if (b!=null) b.sessions.values().removeIf(g->{
            if (!actor.equals(g.player.getUUID()) || !placement.equals(g.placement)) return false;
            removeFile(g);
            return true;
        });
    }

    private static void removeFile(Grant grant) {
        try {
            if (Files.isRegularFile(grant.file) && grant.sessionId.toString().equals(Json.read(grant.file).get("sessionId").getAsString()))
                Files.deleteIfExists(grant.file);
        } catch (IOException | RuntimeException ignored) {
            // The in-memory session is revoked even if the local descriptor cannot be removed.
        }
    }

    static JsonObject manage(ServerPlayer player, Path root, String[] args) throws IOException {
        MinecraftServer server = player.level().getServer();
        String alias = args[1];
        require(alias.matches("[a-zA-Z0-9_-]+"),"ARGUMENTS","Choose an alias without spaces or a directory");
        var bridge = bridges.get(server);
        if (args[0].equals("disconnect")) {
            require(bridge != null,"NO_SESSION","No active session");
            boolean removed = bridge.sessions.values().removeIf(grant -> {
                if (grant.player != player || !grant.alias.equals(alias)) return false;
                removeFile(grant);
                return true;
            });
            require(removed,"NO_SESSION","No matching session");
            return Json.obj("status","REVOKED","alias",alias);
        }
        String right = args[2];
        require(Set.of("query","view","build").contains(right),"ARGUMENTS","Choose query <id>, view or build <id> <rev>");
        String placement = null;
        int revision = 0;
        if (!right.equals("view")) {
            placement = UUID.fromString(args[3]).toString();
            var plan = Json.read(root.resolve(placement).resolve("plan.json"),BuildSession.Plan.class);
            revision = right.equals("build") ? Integer.parseInt(args[4]) : plan.planRevision;
            String permission = right.equals("build") ? "build" : "view";
            require(plan.owner.equals(player.getUUID()) || plan.grants.stream().anyMatch(g ->
                    g.user().equals(player.getUUID()) && g.right().equals(permission)),"FORBIDDEN","No "+permission+" grant");
            require(!plan.archived && plan.planRevision == revision,"STALE_REVISION","Plan revision has changed");
        }
        var file = FabricLoader.getInstance().getConfigDir().resolve("rsl/bridge").resolve(alias+".json");
        if (bridge == null) {
            bridge = new GameBridge(server);
            bridges.put(server,bridge);
        }
        for (var other : bridges.values())
            require(other.sessions.values().stream().noneMatch(g -> g.alias.equals(alias)),"ALIAS_BUSY","Choose another alias");
        Grant grant = new Grant(UUID.randomUUID(),player,player.level().dimension().identifier().toString(),right,placement,revision,alias,file);
        BuildLedger.write(file,Json.obj("sessionId",grant.sessionId,"port",bridge.socket.getLocalPort()));
        bridge.sessions.put(grant.sessionId,grant);
        return Json.obj("status","CONNECTED","alias",alias,"scope",right,"placementId",placement,
                "planRevision",revision,"grant","config/rsl/bridge/"+alias+".json");
    }

    private void serve() {
        while (!socket.isClosed()) {
            try {
                var client = socket.accept();
                Thread.startVirtualThread(() -> exchange(client));
            } catch (IOException closed) { return; }
        }
    }

    private void exchange(Socket client) {
        try (client; var reader = new BufferedReader(new InputStreamReader(client.getInputStream(),StandardCharsets.UTF_8));
             var out = new BufferedWriter(new OutputStreamWriter(client.getOutputStream(),StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            if (line == null) return;
            JsonObject response;
            try {
                JsonObject request = JsonParser.parseString(line).getAsJsonObject();
                response = server.submit(() -> dispatch(request)).join();
            } catch (RuntimeException invalid) {
                response = Json.obj("status","INVALID_REQUEST","error","Invalid request");
            }
            out.write(Json.GSON.toJson(response));
            out.newLine();
            out.flush();
        } catch (IOException closed) {
            // The caller may disconnect. It can read status again before deciding whether to continue.
        }
    }

    private static String token(JsonObject args, String name, String fallback) {
        if (!args.has(name) || args.get(name).isJsonNull()) return fallback;
        String value = args.get(name).getAsString();
        require(!value.isBlank() && value.chars().noneMatch(Character::isWhitespace),"ARGUMENTS","Expected a single " + name);
        return value;
    }

    static void checkActive(ServerPlayer player, BuildSession.Plan plan) {
        check(active.get(),player,plan);
    }

    static Runnable continuation(ServerPlayer player, BuildSession.Plan plan) {
        Grant grant = active.get();
        return () -> check(grant,player,plan);
    }

    private static void check(Grant current, ServerPlayer player, BuildSession.Plan plan) {
        if (current == null) return;
        var b = bridges.get(player.level().getServer());
        require(current.player == player && b != null && b.sessions.get(current.sessionId) == current
                && current.dimension.equals(player.level().dimension().identifier().toString()) && !player.isRemoved()
                && player.level().getPlayerByUUID(player.getUUID()) == player,
                "SESSION_REVOKED","No active player authorization");
        require(plan.placementId.equals(current.placement) && current.revision == plan.planRevision,
                "STALE_REVISION","Grant is not valid for this placement and revision");
    }

    private JsonObject dispatch(JsonObject request) {
        try {
            Grant g = sessions.get(UUID.fromString(request.get("sessionId").getAsString()));
            require(g != null && !g.player.isRemoved() && g.player.level().getServer() == server
                    && g.dimension.equals(g.player.level().dimension().identifier().toString())
                    && g.player.level().getPlayerByUUID(g.player.getUUID()) == g.player,
                    "SESSION_REVOKED","No active player authorization in this dimension");
            String op = request.get("operation").getAsString();
            JsonObject a = request.getAsJsonObject("args");
            String command;
            switch (op) {
                case "projection_preview", "build_plan" -> {
                    require(g.scope.equals("view"),"FORBIDDEN","A view session is required for a new placement");
                    var t = a.getAsJsonObject("target");
                    command = (op.equals("build_plan") ? "plan " : "preview ") + token(a,"name","") +
                            (t==null?" - - -":" " + t.get("x").getAsInt() + " " + t.get("y").getAsInt() + " " + t.get("z").getAsInt()) +
                            " " + token(a,"mode","assist") + " " + token(a,"up","-") + " " + token(a,"forward","-") +
                            " " + token(a,"mirror","-");
                    if (a.has("anchor")) {
                        if (a.get("anchor").isJsonObject()) {
                            var anchor = a.getAsJsonObject("anchor");
                            command += " " + anchor.get("x").getAsInt() + " " + anchor.get("y").getAsInt() + " " + anchor.get("z").getAsInt();
                        } else command += " @" + token(a,"anchor","");
                    }
                }
                case "build_apply","build_resume" -> {
                    String id = token(a,"placementId","");
                    require(g.scope.equals("build") && id.equals(g.placement),"FORBIDDEN","Build session is bound to a single placement");
                    require(g.revision == a.get("planRevision").getAsInt(),"STALE_REVISION","Refresh the authorization");
                    command = (op.equals("build_apply") ? "apply " : "resume ") + id + " " + g.revision
                            + " " + (a.has("count") ? a.get("count").getAsInt() : 1);
                }
                case "build_status" -> {
                    String id = token(a,"placementId","");
                    require(g.placement == null || g.placement.equals(id),"FORBIDDEN","Different placement");
                    command = a.has("page") ? "diff "+id+" "+a.get("page").getAsInt() : "status " + id;
                }
                default -> throw new BuildSession.Pause("INVALID_REQUEST","Unknown building operation");
            }
            active.set(g);
            var result = BuildMod.execute(g.player,command,token(a,"candidateId",null),a.getAsJsonObject("mounts"));
            if (!result.has("error")) g.player.sendSystemMessage(BuildMod.message(result));
            return result;
        } catch (BuildSession.Pause denied) {
            return Json.obj("status",denied.code,"error",denied.getMessage());
        } finally { active.remove(); }
    }
}
