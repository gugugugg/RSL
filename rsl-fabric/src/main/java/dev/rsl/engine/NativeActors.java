package dev.rsl.engine;

import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import dev.rsl.core.*;
import dev.rsl.probe.AfkPlayer;
import dev.rsl.farm.TrialParticipant;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Actors are clientless unless an isolated single-player test supplies a connected participant. */
final class NativeActors {
    private final ServerLevel level;
    private final JsonObject conditions;
    private final Map<String,ServerPlayer> players = new LinkedHashMap<>();
    private String trial;
    final List<JsonObject> events = new ArrayList<>();
    final List<JsonObject> participation = new ArrayList<>();
    private final Map<Integer,List<Scenario.Action>> scheduled=new LinkedHashMap<>();
    private final Map<String,JsonObject> last=new LinkedHashMap<>();
    private final Set<ServerPlayer> participants=new HashSet<>();
    private final Set<ServerLevel> examined=new HashSet<>();
    private final Map<ServerPlayer,Set<Long>> selectedChunks=new HashMap<>();
    private ServerLevel examining;
    private ChunkPos query;
    private final SpawnParticipation decisions;

    NativeActors(ServerLevel level, Scenario scenario, Blueprint candidate, Scenario.Trial plan) {
        this.level = level;
        this.conditions = scenario.conditions();
        decisions=Semantics.isV3(Semantics.revision(scenario.dependencies()))?
                new SpawnParticipation(scenario,candidate,plan,players,participation):null;
    }

    private static Vec3 point(JsonObject p) {
        return new Vec3(p.get("x").getAsDouble(), p.get("y").getAsDouble(), p.get("z").getAsDouble());
    }

    private static void mode(ServerPlayer player, String mode) throws IOException {
        var type = GameType.byName(mode, null);
        if (type == null) throw new IOException("Unknown player mode " + mode);
        player.setGameMode(type);
    }

    void start(Scenario.Trial plan) throws IOException {
        trial = plan.id();
        for (var key : Scenario.playerKeys(conditions)) {
            String name = key.substring("player.".length());
            var data = conditions.getAsJsonObject(key);
            var pos = point(data.getAsJsonObject("pos"));
            var profile = new GameProfile(UUID.nameUUIDFromBytes(("rsl:" + name).getBytes(StandardCharsets.UTF_8)), name);
            var player = TrialParticipant.attach(level,name,pos);
            if(player==null)player=AfkPlayer.attach(level,pos.x,pos.y,pos.z,profile);
            players.put(name, player);
            if (data.has("mode")) mode(player, data.get("mode").getAsString());
            InitialContents.fill(level, player.getInventory(), data);
            record(-plan.warmup(), name, "attach");
            if(data.has("actions"))for(var entry:data.getAsJsonArray("actions")) {
                var step=Json.GSON.fromJson(entry,Scenario.Action.class);
                scheduled.computeIfAbsent(step.gt(),ignored->new ArrayList<>()).add(step);
            }
        }
    }

    List<Scenario.Action> actions(int gt) { return scheduled.getOrDefault(gt,List.of()); }
    ServerLevel dimension(String name) { return players.get(name).level(); }
    ServerPlayer player(String name) { return players.get(name); }

    void selection(ServerLevel world,boolean complete) {
        if(decisions!=null)decisions.selection(world,complete);
    }
    void decision(ChunkPos pos,ServerPlayer player,MobCategory category) {
        if(decisions!=null && examining!=null && pos.equals(query))decisions.consulted(examining,pos,player,category);
    }
    void cap(ChunkPos pos,MobCategory category,boolean accepted) {
        if(decisions!=null && examining!=null && pos.equals(query))decisions.cap(examining,pos,category,accepted);
    }
    void pass(ServerLevel world,ChunkPos pos) {
        examining=world;
        query=pos;
        if(decisions!=null && world!=null)decisions.pass(world,pos);
    }
    void birth(ServerLevel world,ChunkPos pos) {
        if(decisions!=null && examining==world && pos.equals(query))decisions.birth(world,pos);
    }
    void selected(ChunkPos pos,List<ServerPlayer> near) {
        if(examining==null || !pos.equals(query))return;
        if(decisions!=null) {
            decisions.near(near);
            return;
        }
        examined.add(examining);
        for(var player:near)if(players.containsValue(player)) {
            participants.add(player);
            selectedChunks.computeIfAbsent(player,ignored->new LinkedHashSet<>()).add(pos.pack());
        }
    }
    void observe(int gt) {
        if(decisions!=null) {
            decisions.finish(gt);
            return;
        }
        if(gt>0)players.forEach((name,player)->{
            var world=player.level();
            var actual=selectedChunks.getOrDefault(player,Set.of());
            var pos=player.chunkPosition();
            var eligible=world.getChunkSource().chunkMap.getPlayersCloseForSpawning(pos).contains(player);
            String status=participants.contains(player)?"PARTICIPATED":!eligible?"INELIGIBLE":
                    examined.contains(world)?"NOT_SELECTED":"UNKNOWN";
            var row=Json.obj("trial",trial,"name",name,"fromGt",gt,"toGt",gt,"status",status,"eligible",eligible,
                    "participant",TrialParticipant.connected(player)?"connected":"virtual",
                    "dimension",world.dimension().identifier().toString(),"mode",player.gameMode().getName(),
                    "selectedChunks",actual.size(),"position",List.of(player.getX(),player.getY(),player.getZ()));
            var before=last.get(name);
            if(before!=null && row.entrySet().stream().allMatch(e->Set.of("fromGt","toGt").contains(e.getKey())
                    || Objects.equals(e.getValue(),before.get(e.getKey()))))before.addProperty("toGt",gt);
            else {
                last.put(name,row);
                participation.add(row);
            }
        });
        participants.clear();
        selectedChunks.clear();
        examined.clear();
    }

    boolean accepts(Scenario.Action action) {
        return players.containsKey(action.port()) && Set.of("move", "mode", "inventory", "use").contains(action.kind());
    }

    void perform(Scenario.Action action) throws IOException {
        var player = players.get(action.port());
        var data = action.data();
        ServerLevel level=player.level();
        long requestedAt = level.getGameTime();
        switch (action.kind()) {
            case "move" -> {
                var pos=point(data.getAsJsonObject("pos"));
                var destination=data.has("dimension")?NativeWorlds.find(level,data.get("dimension").getAsString()):level;
                if(destination==level && !TrialParticipant.connected(player))player.snapTo(pos);
                else if(!player.teleportTo(destination,pos.x,pos.y,pos.z,Set.of(),player.getYRot(),player.getXRot(),false))
                    throw new IOException("Player transfer rejected "+action.port());
            }
            case "mode" -> mode(player, data.get("mode").getAsString());
            case "inventory" -> InitialContents.fill(level, player.getInventory(), data);
            case "use" -> {
                var at = NativeBlocks.blockPos(Json.GSON.fromJson(data.get("pos"), Pos.class));
                var face = Direction.byName(data.get("face").getAsString());
                if (face == null || !level.isLoaded(at) || !player.isWithinBlockInteractionRange(at, 0)
                        || !player.mayInteract(level, at)) throw new IOException("Unreachable target " + at);
                if (data.has("slot")) player.getInventory().setSelectedSlot(data.get("slot").getAsInt());
                var hit = new BlockHitResult(Vec3.atCenterOf(at).relative(face, .5), face, at, false);
                var before = level.getBlockState(at);
                int slot = player.getInventory().getSelectedSlot();
                var held = InitialContents.readStack(level,player.getMainHandItem());
                var result = player.gameMode.useItemOn(player, level, player.getMainHandItem(), InteractionHand.MAIN_HAND, hit);
                var event = readback(action, requestedAt, result.consumesAction());
                event.add("pos", data.get("pos"));
                event.add("face", data.get("face"));
                event.addProperty("before", before.toString());
                event.addProperty("after", level.getBlockState(at).toString());
                event.addProperty("selectedSlot",slot);
                event.add("handBefore",held);
                event.add("handAfter",InitialContents.readStack(level,player.getMainHandItem()));
                event.addProperty("consumed", result.consumesAction());
                return;
            }
            default -> throw new IOException("Unsupported player request " + action.kind());
        }
        boolean accepted = switch (action.kind()) {
            case "move" -> player.position().equals(point(data.getAsJsonObject("pos"))) &&
                    (!data.has("dimension") || player.level().dimension().identifier().toString().equals(data.get("dimension").getAsString()));
            case "mode" -> player.gameMode.getGameModeForPlayer().getName().equals(data.get("mode").getAsString());
            default -> true; // InitialContents.fill has verified each inventory slot.
        };
        readback(action, requestedAt, accepted);
    }

    private JsonObject readback(Scenario.Action action, long requestedAt, boolean accepted) {
        var row = record(action.gt(), action.port(), action.kind());
        row.add("request", action.data());
        row.add("source",Json.GSON.toJsonTree(action.source()));
        row.addProperty("requestedNativeTime", requestedAt);
        row.addProperty("accepted", accepted);
        if (accepted) {
            row.addProperty("effectiveNativeTime", level.getGameTime());
            row.addProperty("effectiveGt", action.gt() + level.getGameTime() - requestedAt);
        }
        return row;
    }

    private JsonObject record(int gt, String name, String kind) {
        var p = players.get(name);
        var event = Json.obj("trial", trial, "gt", gt, "nativeTime", level.getGameTime(),
                "participant",TrialParticipant.connected(p)?"connected":"virtual",
                "name", name, "uuid", p.getUUID(), "action", kind,
                "dimension",p.level().dimension().identifier().toString(),"connected",p.connection.isAcceptingMessages(),
                "position", List.of(p.getX(), p.getY(), p.getZ()), "mode", p.gameMode.getGameModeForPlayer().getName(),
                "inventory", InitialContents.inventory(level, p.getInventory()));
        events.add(event);
        return event;
    }

    void clear(int gt) {
        players.forEach((name, player) -> {
            record(gt, name, "detach");
            if(!TrialParticipant.connected(player))player.level().removePlayerImmediately(player, Entity.RemovalReason.DISCARDED);
        });
        players.clear();
    }
}
