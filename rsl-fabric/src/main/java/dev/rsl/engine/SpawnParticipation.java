package dev.rsl.engine;

import com.google.gson.JsonObject;
import dev.rsl.core.*;
import dev.rsl.farm.TrialParticipant;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** Observe the actual selection pass. A later actor sample cannot reconstruct a cap decision. */
final class SpawnParticipation {
    private record Subject(String name,SpawnTarget target) {}
    private final Map<String,ServerPlayer> players;
    private final Map<String,Map<Long,SpawnTarget>> targets=new LinkedHashMap<>();
    private final Map<SpawnTarget,Pass> current=new LinkedHashMap<>();
    private final Map<Subject,JsonObject> last=new HashMap<>();
    private final List<JsonObject> output;
    private final String trial;

    SpawnParticipation(Scenario scenario,Blueprint candidate,Scenario.Trial plan,
                       Map<String,ServerPlayer> players,List<JsonObject> output) {
        this.trial=plan.id();
        this.players=players;
        this.output=output;
        var installation=Installation.of(candidate,scenario);
        var requested=SpawnTarget.trial(installation,plan);
        if(requested.isEmpty() && (!Scenario.playerKeys(scenario.conditions()).isEmpty()
                || scenario.conditions().has("naturalSpawning") && scenario.conditions().get("naturalSpawning").getAsBoolean()))
            requested=SpawnTarget.site(installation);
        for(var target:requested)targets.computeIfAbsent(target.dimension(),k->new LinkedHashMap<>())
                .put(ChunkPos.pack(target.x(),target.z()),target);
    }

    private static String dimension(ServerLevel world) { return world.dimension().identifier().toString(); }
    private static final class Snapshot {
        boolean client,online,eligible;
        String dimension,mode;
        Vec3 position;
        final Set<MobCategory> categories=EnumSet.noneOf(MobCategory.class);
        void capture(ServerPlayer p) {
            client=TrialParticipant.connected(p);
            online=!p.isRemoved() && p.level().players().contains(p) && (!client || p.connection.isAcceptingMessages());
            dimension=dimension(p.level());
            mode=p.gameMode().getName();
            position=p.position();
        }
        JsonObject record(ServerPlayer p) {
            return obj("uuid",p.getUUID(),"participant",client?"connected":"virtual","online",online,
                    "dimension",dimension,"mode",mode,"position",List.of(position.x,position.y,position.z));
        }
    }
    private static JsonObject snapshot(ServerPlayer p) {
        var value=new Snapshot();
        value.capture(p);
        return value.record(p);
    }

    // A pack may start outside the subscription and walk across its edge before spawning.
    // Keep one pass in scratch space. Only a successful, observed birth retains an extra chunk.
    private final Map<ServerPlayer,Snapshot> pending=new IdentityHashMap<>();
    private final Map<MobCategory,Boolean> pendingCaps=new EnumMap<>(MobCategory.class);
    private boolean captured,tracking;
    private Pass active;

    private final class Pass {
        final Map<String,JsonObject> rows=new LinkedHashMap<>();
        final JsonObject caps=new JsonObject();
        final long time;
        boolean visited,complete;
        Pass(ServerLevel world,SpawnTarget target,boolean extra) {
            time=world.getGameTime();
            var pos=new ChunkPos(target.x(),target.z());
            var source=world.getChunkSource();
            var eligible=extra?List.<ServerPlayer>of():source.chunkMap.getPlayersCloseForSpawning(pos);
            var chunk=obj("trial",trial,"target",target,"loaded",source.hasChunk(target.x(),target.z()),
                    "blockTicking",world.isPositionTickingWithEntitiesLoaded(pos.pack()),
                    "entityTicking",world.areEntitiesActuallyLoadedAndTicking(pos),
                    "naturalSpawning",world.getGameRules().get(GameRules.SPAWN_MOBS));
            if(players.isEmpty()) {
                chunk.addProperty("scope","CHUNK_ONLY");
                rows.put("",chunk);
            }
            players.forEach((name,p)->{
                var row=chunk.deepCopy();
                row.addProperty("name",name);
                row.addProperty("scope","PLAYER_AND_CHUNK");
                row.addProperty("phase","selection");
                if(extra) {
                    var state=pending.get(p);
                    if(state==null)return;
                    state.record(p).entrySet().forEach(e->row.add(e.getKey(),e.getValue()));
                    row.addProperty("eligible",state.eligible);
                    row.addProperty("scope","SPAWN_ORIGIN");
                    if(!state.categories.isEmpty()) {
                        row.addProperty("phase","localMobCap");
                        row.add("categories",Json.GSON.toJsonTree(state.categories.stream().map(MobCategory::getName).toList()));
                    }
                } else {
                    snapshot(p).entrySet().forEach(e->row.add(e.getKey(),e.getValue()));
                    row.addProperty("eligible",eligible.contains(p) && row.get("online").getAsBoolean());
                }
                rows.put(name,row);
            });
        }
        void consulted(ServerPlayer player,MobCategory category) {
            players.forEach((name,p)->{
                if(p!=player)return;
                var row=rows.get(name);
                if(row==null)return;
                snapshot(p).entrySet().forEach(e->row.add(e.getKey(),e.getValue()));
                row.addProperty("phase","localMobCap");
                if(!row.has("categories"))row.add("categories",new com.google.gson.JsonArray());
                row.getAsJsonArray("categories").add(category.getName());
            });
        }
        void emit(int gt,SpawnTarget target) {
            rows.forEach((name,row)->{
                row.addProperty("selectionComplete",complete);
                row.addProperty("spawnPass",visited);
                row.add("localCap",caps);
                String status=!complete || name.isEmpty()?"UNKNOWN":row.has("categories")?"PARTICIPATED":
                        row.get("eligible").getAsBoolean()?"NOT_SELECTED":"INELIGIBLE";
                row.addProperty("status",status);
                append(new Subject(name,target),gt,time,row);
            });
        }
    }

    private void append(Subject key,int gt,long time,JsonObject row) {
        var previous=last.get(key);
        if(previous!=null && previous.get("toGt").getAsInt()+1==gt &&
                previous.get("lastNativeTime").getAsLong()+1==time &&
                previous.size()==row.size()+4 &&
                row.entrySet().stream().allMatch(e->e.getValue().equals(previous.get(e.getKey())))) {
            previous.addProperty("toGt",gt);
            previous.addProperty("lastNativeTime",time);
            return;
        }
        row.addProperty("fromGt",gt);
        row.addProperty("toGt",gt);
        row.addProperty("firstNativeTime",time);
        row.addProperty("lastNativeTime",time);
        last.put(key,row);
        output.add(row);
    }

    void selection(ServerLevel world,boolean complete) {
        String dimension=dimension(world);
        var requested=targets.get(dimension);
        if(requested==null)return;
        if(!complete)for(var target:requested.values())current.put(target,new Pass(world,target,false));
        else current.forEach((target,pass)->{
            if(dimension.equals(target.dimension()))pass.complete=true;
        });
    }
    void pass(ServerLevel world,ChunkPos pos) {
        var byPosition=targets.get(dimension(world));
        tracking=byPosition!=null && !current.isEmpty();
        active=tracking?current.get(byPosition.get(pos.pack())):null;
        if(active!=null)active.visited=true;
        else if(tracking) {
            captured=false;
            pendingCaps.clear();
        }
    }
    void near(List<ServerPlayer> nearby) {
        if(!tracking || active!=null || captured)return;
        captured=true;
        for(var player:players.values()) {
            var state=pending.computeIfAbsent(player,p->new Snapshot());
            state.capture(player);
            state.categories.clear();
            state.eligible=state.online && nearby.contains(player);
        }
    }
    void birth(ServerLevel world,ChunkPos pos) {
        if(!tracking || active!=null || !captured)return;
        var target=new SpawnTarget(dimension(world),pos.x(),pos.z());
        active=new Pass(world,target,true);
        active.visited=true;
        pendingCaps.forEach((category,accepted)->active.caps.addProperty(category.getName(),accepted));
        current.put(target,active);
    }
    void consulted(ServerLevel world,ChunkPos pos,ServerPlayer player,MobCategory category) {
        if(active!=null)active.consulted(player,category);
        else if(tracking && captured) {
            var state=pending.get(player);
            if(state!=null)state.categories.add(category);
        }
    }
    void cap(ServerLevel world,ChunkPos pos,MobCategory category,boolean accepted) {
        if(active!=null)active.caps.addProperty(category.getName(),accepted);
        else if(tracking && captured)pendingCaps.put(category,accepted);
    }
    void finish(int gt) {
        if(gt>0)current.forEach((target,pass)->pass.emit(gt,target));
        current.clear();
    }
}
