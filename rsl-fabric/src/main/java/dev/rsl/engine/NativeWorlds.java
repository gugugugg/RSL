package dev.rsl.engine;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.profile.TargetProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.gamerules.GameRules;
import java.io.IOException;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** Keep a separate coordinate space per ServerLevel, with one server clock and event order. */
final class NativeWorlds {
    final Map<ServerLevel,NativeLayout> levels=new LinkedHashMap<>();
    final Map<String,NativeLayout> parts=new LinkedHashMap<>();
    final Map<String,NativeLayout> terminals=new LinkedHashMap<>();
    final Map<String,NativeLayout.Port> ports=new LinkedHashMap<>();
    final Map<String,Pos> mounts=new LinkedHashMap<>();
    final Map<String,String> dimensions=new LinkedHashMap<>();
    final Set<String> powerInputs=new LinkedHashSet<>();
    final Set<String> drivers=new LinkedHashSet<>();
    final List<JsonObject> overlays=new ArrayList<>();
    final List<JsonObject> commands=new ArrayList<>();
    private record Requested(ServerLevel level,ChunkPos chunk) {}
    private final Map<Requested,JsonObject> pendingChunks=new LinkedHashMap<>();
    private final Map<ServerLevel,Blueprint> sections=new LinkedHashMap<>();
    private final List<NativeSite> sites=new ArrayList<>();
    final Scenario scenario;
    private final Blueprint blueprint;
    final ServerLevel primary;
    final String chunkMode;

    static ServerLevel find(ServerLevel origin,String dimension) throws IOException {
        var key=ResourceKey.create(Registries.DIMENSION,Identifier.parse(dimension));
        var level=origin.getServer().getLevel(key);
        if(level==null)throw new IOException("Unavailable target dimension "+dimension);
        return level;
    }

    static void configure(ServerLevel level,Scenario scenario) throws IOException {
        var server=level.getServer();
        var c=scenario.conditions();
        if(c.has("difficulty")) {
            var difficulty=net.minecraft.world.Difficulty.valueOf(c.get("difficulty").getAsString().toUpperCase(Locale.ROOT));
            server.setDifficulty(difficulty,true);
            if(level.getDifficulty()!=difficulty)throw new IOException("Rejected difficulty "+difficulty);
        }
        if(c.has("viewDistance"))server.getPlayerList().setViewDistance(c.get("viewDistance").getAsInt());
        if(c.has("simulationDistance"))server.getPlayerList().setSimulationDistance(c.get("simulationDistance").getAsInt());
        if(c.has("time")) {
            var clock=server.registryAccess().lookupOrThrow(Registries.WORLD_CLOCK)
                    .getOrThrow(net.minecraft.world.clock.WorldClocks.OVERWORLD);
            level.clockManager().setTotalTicks(clock,c.get("time").getAsLong());
        }
        for(var world:server.getAllLevels()) {
            var rules=world.getGameRules();
            if(c.has("naturalSpawning") || c.has("mobSpawning")) {
                boolean spawn=c.get(c.has("naturalSpawning")?"naturalSpawning":"mobSpawning").getAsBoolean();
                rules.set(GameRules.SPAWN_MOBS,spawn,server);
                world.getChunkSource().setSpawnSettings(spawn);
            }
            if(c.has("randomTickSpeed"))rules.set(GameRules.RANDOM_TICK_SPEED,c.get("randomTickSpeed").getAsInt(),server);
            if(c.has("daylightCycle"))rules.set(GameRules.ADVANCE_TIME,c.get("daylightCycle").getAsBoolean(),server);
            if(c.has("weatherCycle"))rules.set(GameRules.ADVANCE_WEATHER,c.get("weatherCycle").getAsBoolean(),server);
            if(c.has("weather") && world.canHaveWeather()) {
                String weather=c.get("weather").getAsString();
                if(!Set.of("clear","rain","thunder").contains(weather))throw new IOException("Unknown weather "+weather);
                boolean rain=!weather.equals("clear"),thunder=weather.equals("thunder");
                var data=world.getWeatherData();
                data.setClearWeatherTime(0);
                data.setRaining(rain);
                data.setThundering(thunder);
                world.setRainLevel(rain?1:0);
                world.setThunderLevel(thunder?1:0);
            }
        }
    }

    NativeWorlds(ServerLevel first,Blueprint bp,Scenario scenario,TargetProfile profile) throws IOException {
        this.primary=first;
        this.blueprint=bp;
        this.scenario=scenario;
        var binding=Installation.of(bp,scenario);
        var groups=new LinkedHashMap<ServerLevel,List<Blueprint.Part>>();
        for(var part:bp.parts()) {
            var dimension=binding.dimension(part.id());
            var world=find(first,dimension);
            dimensions.put(part.id(),dimension);
            groups.computeIfAbsent(world,k->new ArrayList<>()).add(new Blueprint.Part(part.id(),dimension,part.anchor(),
                    part.min(),part.max(),part.runMin(),part.runMax()));
        }
        for(var group:groups.entrySet()) {
            var world=group.getKey();
            var ids=new LinkedHashSet<String>();
            for(var p:group.getValue())ids.add(p.id());
            var section=new Blueprint(bp.candidateId(),bp.designId(),bp.profileId(),bp.name(),group.getValue(),
                    groups.size()==1?bp.cells():bp.cells().stream().filter(c->ids.contains(c.part())).toList(),
                    bp.ports().stream().filter(c->ids.contains(c.part())).toList(),
                    bp.entities().stream().filter(c->ids.contains(c.get("part").getAsString())).toList(),
                    bp.blockEntities().stream().filter(c->ids.contains(c.get("part").getAsString())).toList(),bp.metadata());
            var layout=new NativeLayout(world,section,scenario,profile,binding);
            levels.put(world,layout);
            sections.put(world,section);
            ids.forEach(id->parts.put(id,layout));
            layout.ports.keySet().forEach(name->terminals.put(name,layout));
            mounts.putAll(layout.mounts);
            ports.putAll(layout.ports);
            powerInputs.addAll(layout.powerInputs);
            drivers.addAll(layout.drivers.keySet());
        }
        chunkMode=levels.get(first).chunkMode;
    }

    void overlay() throws IOException {
        if(!scenario.conditions().has("overlays"))return;
        for(var entry:scenario.conditions().getAsJsonArray("overlays")) {
            var patch=entry.getAsJsonObject();
            var world=patch.has("dimension")?find(primary,patch.get("dimension").getAsString()):primary;
            var region=Json.GSON.fromJson(patch.get("region"),dev.rsl.space.Region.class);
            var properties=new LinkedHashMap<String,String>();
            if(patch.has("state"))patch.getAsJsonObject("state").entrySet().forEach(e->properties.put(e.getKey(),e.getValue().getAsString()));
            var state=NativeBlocks.decode(patch.get("block").getAsString(),properties);
            for(var p:region) {
                var at=NativeBlocks.blockPos(p);
                var previous=world.getBlockState(at);
                var requested=previous.is(state.getBlock())?NativeBlocks.withProperties(previous,properties):state;
                world.setBlockAndUpdate(at,requested);
                if(patch.has("nbt"))InitialContents.overlay(world,at,patch);
                var actual=world.getBlockState(at);
                overlays.add(obj("dimension",world.dimension().identifier().toString(),"world",p,"before",previous.toString(),
                        "requested",requested.toString(),"after",actual.toString()));
                if(!actual.is(state.getBlock()))throw new IOException("Overlay rejected at "+p);
            }
        }
    }

    JsonObject inspect() {
        for(var entry:sections.entrySet())sites.add(new NativeSite(entry.getKey(),entry.getValue(),scenario));
        return siteReport();
    }
    void boundary(int gt,String phase) { for(var site:sites)site.boundary(gt,phase); }
    JsonObject siteReport() {
        var result=sites.getFirst().report(scenario);
        for(int i=1;i<sites.size();i++) {
            var next=sites.get(i).report(scenario);
            for(String field:List.of("chunks","conflicts","unknown"))result.getAsJsonArray(field).addAll(next.getAsJsonArray(field));
            if(next.get("status").getAsString().equals("FAIL") || result.get("status").getAsString().equals("PASS"))
                result.add("status",next.get("status"));
        }
        result.add("dimensions",Json.GSON.toJsonTree(dimensions));
        SiteCase.annotate(blueprint,scenario,result);
        return result;
    }
    List<NativeLayout.Chunk> readyChunks(boolean install) {
        var chunks=new ArrayList<NativeLayout.Chunk>();
        for(var section:levels.values()) {
            var ready=section.readyChunks(install);
            if(ready.isEmpty())return List.of();
            chunks.addAll(ready);
        }
        return chunks;
    }
    List<NativeLayout.PowerFixture> install(Set<String> powerDrivers) throws IOException {
        var fixtures=new ArrayList<NativeLayout.PowerFixture>();
        for(var layout:levels.values()) {
            var selected=new LinkedHashSet<>(powerDrivers);
            selected.retainAll(layout.powerInputs);
            fixtures.addAll(layout.install(selected));
        }
        return fixtures;
    }
    void startChunks() { levels.values().forEach(NativeLayout::startChunks); }
    JsonObject control(Scenario.Action action,String id) throws IOException {
        var data=action.data();
        var world=data.has("dimension")?find(primary,data.get("dimension").getAsString()):primary;
        var layout=levels.get(world);
        int x=data.get("x").getAsInt(),z=data.get("z").getAsInt();
        if(!chunkMode.equals("scripted"))throw new IOException("Chunk actions require chunks = scripted");
        var target=new ChunkPos(x,z);
        if(layout!=null)layout.chunks.add(target);
        world.setChunkForced(x,z,data.get("loaded").getAsBoolean());
        boolean forced=world.getForceLoadedChunks().contains(target.pack());
        var row=obj("trial",id,"gt",action.gt(),"nativeTime",primary.getGameTime(),
                "dimension",world.dimension().identifier().toString(),"request",data,"forced",forced,
                "loaded",world.getChunkSource().hasChunk(x,z),"accepted",forced==data.get("loaded").getAsBoolean());
        commands.add(row);
        var prior=pendingChunks.put(new Requested(world,target),row);
        if(prior!=null)prior.addProperty("supersededAt",primary.getGameTime());
        readChunks("action");
        return row;
    }
    void readChunks(String phase) {
        pendingChunks.entrySet().removeIf(e->{
            var world=e.getKey().level;
            var target=e.getKey().chunk;
            var row=e.getValue();
            boolean loaded=world.getChunkSource().hasChunk(target.x(),target.z());
            boolean scheduled=world.isPositionTickingWithEntitiesLoaded(target.pack());
            boolean ticking=world.areEntitiesActuallyLoadedAndTicking(target);
            boolean requested=row.getAsJsonObject("request").get("loaded").getAsBoolean();
            long time=primary.getGameTime(),gt=time-row.get("nativeTime").getAsLong()+row.get("gt").getAsInt();
            if(loaded==requested && !row.has("effectiveGt")) {
                row.addProperty("effectiveGt",gt);
                row.addProperty("effectiveNativeTime",time);
                row.addProperty("effectivePhase",phase);
                row.addProperty("effectiveLoaded",loaded);
            }
            recordTicking(row,"blockTicking",phase,scheduled,requested,gt,time);
            recordTicking(row,"entityTicking",phase,ticking,requested,gt,time);
            return loaded==requested && scheduled==requested && ticking==requested;
        });
    }

    private static void recordTicking(JsonObject row,String key,String phase,boolean observed,boolean requested,
                                      long gt,long time) {
        if(observed!=requested || row.has(key+"Gt"))return;
        row.addProperty(key,observed);
        row.addProperty(key+"Gt",gt);
        row.addProperty(key+"NativeTime",time);
        row.addProperty(key+"Phase",phase);
    }
}
