package dev.rsl.farm;

import com.google.gson.*;
import dev.rsl.core.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static dev.rsl.core.Json.obj;

/** A pre-action checkpoint. The engine rebuilds the script prefix, then installs the saved native state. */
final class TrialImages {
    private static final String FORMAT="rsl.pre/2";
    private TrialImages() {}

    static JsonObject checkpoint(Blueprint bp,Scenario spec,Scenario.Trial plan,Path out,
                                 Map<String,TrialHistory.Scope> scopes,JsonObject request,int gt,JsonObject cursors)
            throws IOException {
        var result=obj("gt",gt,"phase","pre","trial",plan.id(),"applied",false);
        boolean replay=request.has("snapshot");
        var worlds=new JsonObject();
        var coverage=new JsonArray();
        try {
            for(var scope:scopes.values()) {
                var data=save(scope);
                worlds.add(scope.id(),data);
                var summary=obj("part",scope.id(),"dimension",data.get("dimension"),"bounds",data.get("bounds"),
                        "gameTime",data.get("gameTime"),"random",data.get("random").getAsJsonObject().get("type"),
                        "chunks",data.get("chunks"),"entities",data.getAsJsonArray("entities").size(),
                        "inventories",data.get("inventories"),"players",data.getAsJsonArray("players").size(),
                        "blockTicks",data.get("blockTicks"),"fluidTicks",data.get("fluidTicks"),
                        "blockEvents",data.get("blockEvents"));
                coverage.add(summary);
            }
        } catch(Exception ex) {
            result.addProperty("reason","CAPTURE_GAP "+ex);
            return result;
        }
        var image=obj("format",FORMAT,"gt",gt,"phase","pre","trial",plan.id(),"parent",out.getFileName().toString(),
                "candidateId",bp.candidateId(),"specId",spec.specId(),"profileId",bp.profileId(),
                "game",scopes.values().iterator().next().level().getServer().getServerVersion(),
                "cursors",cursors,"worlds",worlds);
        result.add("coverage",coverage);
        result.add("cursors",cursors.deepCopy());
        if(!replay) {
            String file="history/"+spec.trials().indexOf(plan)+"/pre-"+gt+".rssp";
            Json.write(out.resolve(file),image);
            result.addProperty("path",file);
            result.addProperty("saved",true);
            return result;
        }
        Path source=Path.of(request.get("snapshot").getAsString());
        if(!Files.isRegularFile(source)) {
            result.addProperty("reason","SNAPSHOT_MISSING");
            return result;
        }
        boolean installing=false;
        try {
            var original=Json.read(source);
            for(String field:List.of("format","gt","phase","trial","candidateId","profileId","game","cursors"))
                require(image.get(field).equals(original.get(field)),field);
            require(original.get("parent").equals(request.get("parentRunId")),"parentRunId");
            require(original.get("specId").equals(request.get("baseSpecId")),"baseSpecId");
            var target=original.getAsJsonObject("worlds");
            require(target.keySet().equals(worlds.keySet()),"partitions");
            for(var key:worlds.keySet()) {
                var baseline=worlds.getAsJsonObject(key);
                var saved=target.getAsJsonObject(key);
                validate(baseline,saved);
                if(request.has("exploratory") && request.get("exploratory").getAsBoolean())
                    for(String field:List.of("blocks","blockTicks","fluidTicks","blockEvents"))
                        require(baseline.get(field).equals(saved.get(field)),"branch pre "+key+"/"+field);
            }
            installing=true;
            for(var scope:scopes.values())apply(scope,target.getAsJsonObject(scope.id()));
            for(var scope:scopes.values()) {
                var actual=save(scope);
                var expected=target.getAsJsonObject(scope.id());
                for(String field:List.of("blocks","entities","blockTicks","fluidTicks","blockEvents","random","clock"))
                    require(expected.get(field).equals(actual.get(field)),"restored "+scope.id()+"/"+field);
            }
            result.addProperty("applied",true);
            result.addProperty("parentRunId",original.get("parent").getAsString());
            result.addProperty("cursorVerified",true);
        } catch(Exception ex) {
            if(installing)try {
                for(var scope:scopes.values())apply(scope,worlds.getAsJsonObject(scope.id()));
            } catch(Exception failed) { throw new IOException("SNAPSHOT_ROLLBACK_FAILED "+failed,ex); }
            result.addProperty("reason","SNAPSHOT_GAP "+ex);
        }
        return result;
    }

    private static void require(boolean ok,String field) throws IOException {
        if(!ok)throw new IOException(field);
    }
    private static void validate(JsonObject actual,JsonObject saved) throws IOException {
        for(String field:List.of("dimension","seed","bounds","chunks","weather","players"))
            require(actual.get(field).equals(saved.get(field)),field);
        for(String field:List.of("gameTime","clock","random","blocks","entities","inventories","blockTicks","fluidTicks","blockEvents"))
            require(saved.has(field),field);
        require(saved.getAsJsonArray("players").isEmpty(),"player state needs live controller");
        var present=actual.getAsJsonArray("entities");
        var prior=saved.getAsJsonArray("entities");
        require(present.size()==prior.size(),"entity count");
        for(int i=0;i<prior.size();i++) {
            var a=present.get(i).getAsJsonObject();
            var b=prior.get(i).getAsJsonObject();
            require(a.get("type").equals(b.get("type")) && a.get("uuid").equals(b.get("uuid")),"entity identity");
            require(b.get("supported").getAsBoolean(),"entity AI or controller");
            require(b.has("nbt") && b.has("random") && b.has("tickCount"),"entity state");
        }
    }
    private static BoundingBox box(TrialHistory.Scope scope) {
        var b=scope.bounds();
        return new BoundingBox((int)b.minX,(int)b.minY,(int)b.minZ,(int)b.maxX-1,(int)b.maxY-1,(int)b.maxZ-1);
    }
    private static Iterable<BlockPos> cells(BoundingBox b) {
        return BlockPos.betweenClosed(b.minX(),b.minY(),b.minZ(),b.maxX(),b.maxY(),b.maxZ());
    }
    private static JsonObject save(TrialHistory.Scope scope) throws Exception {
        var level=scope.level();
        var b=box(scope);
        var image=obj("dimension",level.dimension().identifier().toString(),"seed",level.getSeed(),
                "bounds",List.of(b.minX(),b.minY(),b.minZ(),b.maxX(),b.maxY(),b.maxZ()),
                "clock",level.getDefaultClockTime(),"gameTime",level.getGameTime(),
                "weather",List.of(level.isRaining(),level.isThundering()),
                "players",level.players().stream().map(p->obj("id",p.getUUID(),"mode",p.gameMode.getGameModeForPlayer().getName(),
                        "position",List.of(p.getX(),p.getY(),p.getZ()))).toList());
        var chunks=new JsonArray();
        var blockTicks=new ArrayList<ScheduledTick<Block>>();
        var fluidTicks=new ArrayList<ScheduledTick<Fluid>>();
        for(int x=b.minX()>>4;x<=b.maxX()>>4;x++)for(int z=b.minZ()>>4;z<=b.maxZ()>>4;z++) {
            var at=new ChunkPos(x,z);
            var chunk=level.getChunkSource().getChunkNow(x,z);
            require(chunk!=null,"unloaded "+at);
            chunks.add(obj("x",x,"z",z,"forced",level.getForceLoadedChunks().contains(at.pack()),
                    "ticking",level.areEntitiesActuallyLoadedAndTicking(at)));
            ((LevelChunkTicks<Block>)chunk.getBlockTicks()).getAll().filter(t->b.isInside(t.pos())).forEach(blockTicks::add);
            ((LevelChunkTicks<Fluid>)chunk.getFluidTicks()).getAll().filter(t->b.isInside(t.pos())).forEach(fluidTicks::add);
        }
        image.add("chunks",chunks);
        image.add("blockTicks",schedule(blockTicks,level.getGameTime()));
        image.add("fluidTicks",schedule(fluidTicks,level.getGameTime()));
        var events=new JsonArray();
        for(String k:List.of("blockEvents","blockEventsToReschedule")) {
            for(Object item:(Iterable<?>)field(level,k).get(level)) {
                var event=(BlockEventData)item;
                if(!b.isInside(event.pos()))continue;
                require(k.equals("blockEvents"),"deferred block events");
                events.add(obj("pos",event.pos().asLong(),"block",BuiltInRegistries.BLOCK.getKey(event.block()).toString(),
                        "a",event.paramA(),"b",event.paramB()));
            }
        }
        image.add("blockEvents",events);
        var blocks=new JsonArray();
        int inventories=0;
        for(var p:cells(b)) {
            var state=level.getBlockState(p);
            if(state.isAir())continue;
            var row=obj("pos",p.asLong(),"state",NbtUtils.writeBlockState(state).toString());
            var be=level.getBlockEntity(p);
            if(be!=null) {
                row.addProperty("be",be.saveWithFullMetadata(level.registryAccess()).toString());
                if(be instanceof net.minecraft.world.Container)inventories++;
            }
            blocks.add(row);
        }
        image.add("blocks",blocks);
        image.addProperty("inventories",inventories);
        var entities=new JsonArray();
        var collector=new ProblemReporter.Collector();
        var local=new ArrayList<>(level.getEntities((Entity)null,scope.bounds()));
        local.sort(Comparator.comparingInt(Entity::getId));
        for(var e:local) {
            var output=TagValueOutput.createWithContext(collector,level.registryAccess());
            require(e.save(output) && !collector.hasAnyProblems(),"entity "+collector.getReport());
            entities.add(obj("uuid",e.getUUID(),"type",BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString(),
                    "tickCount",e.tickCount,"previous",List.of(e.xo,e.yo,e.zo),"nbt",output.buildResult().toString(),
                    "random",random(e.getRandom()),"supported",e instanceof ItemEntity));
        }
        image.add("entities",entities);
        var worldRandom=random(level.getRandom());
        worldRandom.addProperty("randValue",field(level,"randValue").getInt(level));
        image.add("random",worldRandom);
        return image;
    }

    private static JsonArray schedule(List<? extends ScheduledTick<?>> source,long now) {
        var rows=new JsonArray();
        source.sort(ScheduledTick.DRAIN_ORDER);
        for(var tick:source) {
            String key=tick.type() instanceof Block block?BuiltInRegistries.BLOCK.getKey(block).toString():
                    BuiltInRegistries.FLUID.getKey((Fluid)tick.type()).toString();
            rows.add(obj("id",key,"pos",tick.pos().asLong(),"remaining",tick.triggerTick()-now,
                    "priority",tick.priority().getValue(),"order",tick.subTickOrder()));
        }
        return rows;
    }

    private static void apply(TrialHistory.Scope scope,JsonObject image) throws Exception {
        var level=scope.level();
        level.dimensionType().defaultClock().ifPresent(clock->
                level.clockManager().setTotalTicks(clock,image.get("clock").getAsLong()));
        var b=box(scope);
        var collector=new ProblemReporter.Collector();
        var registry=level.registryAccess().lookupOrThrow(Registries.BLOCK);
        var saved=new HashMap<Long,JsonObject>();
        for(var e:image.getAsJsonArray("blocks")) {
            var row=e.getAsJsonObject();
            long key=row.get("pos").getAsLong();
            require(b.isInside(BlockPos.of(key)) && saved.putIfAbsent(key,row)==null,"block position");
        }
        int flags=Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SKIP_ON_PLACE | Block.UPDATE_SUPPRESS_DROPS
                | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS | Block.UPDATE_SKIP_SHAPE_UPDATE_ON_WIRE;
        for(var p:cells(b)) {
            var row=saved.get(p.asLong());
            var desired=row==null?net.minecraft.world.level.block.Blocks.AIR.defaultBlockState():
                    NbtUtils.readBlockState(registry,TagParser.parseCompoundFully(row.get("state").getAsString()));
            if(level.getBlockState(p)!=desired) {
                level.setBlock(p.immutable(),desired,flags);
                require(level.getBlockState(p)==desired,"block "+p);
            }
            if(row!=null && row.has("be")) {
                var be=level.getBlockEntity(p);
                require(be!=null,"block entity "+p);
                be.loadWithComponents(TagValueInput.create(collector,level.registryAccess(),
                        TagParser.parseCompoundFully(row.get("be").getAsString())));
                be.setChanged();
            }
        }
        level.getBlockTicks().clearArea(b);
        level.getFluidTicks().clearArea(b);
        for(String k:List.of("blockTicks","fluidTicks"))for(var entry:image.getAsJsonArray(k)) {
            var tick=entry.getAsJsonObject();
            var pos=BlockPos.of(tick.get("pos").getAsLong());
            require(b.isInside(pos),"scheduled target");
            var id=Identifier.parse(tick.get("id").getAsString());
            long at=level.getGameTime()+tick.get("remaining").getAsLong();
            long order=tick.get("order").getAsLong();
            var priority=TickPriority.byValue(tick.get("priority").getAsInt());
            if(k.equals("blockTicks"))level.getBlockTicks().schedule(new ScheduledTick<>(
                    BuiltInRegistries.BLOCK.getOptional(id).orElseThrow(),pos,at,priority,order));
            else level.getFluidTicks().schedule(new ScheduledTick<>(
                    BuiltInRegistries.FLUID.getOptional(id).orElseThrow(),pos,at,priority,order));
        }
        level.clearBlockEvents(b);
        for(var entry:image.getAsJsonArray("blockEvents")) {
            var row=entry.getAsJsonObject();
            var pos=BlockPos.of(row.get("pos").getAsLong());
            require(b.isInside(pos),"block event");
            level.blockEvent(pos,BuiltInRegistries.BLOCK.getOptional(Identifier.parse(row.get("block").getAsString())).orElseThrow(),
                    row.get("a").getAsInt(),row.get("b").getAsInt());
        }
        for(var entry:image.getAsJsonArray("entities")) {
            var row=entry.getAsJsonObject();
            var entity=level.getEntity(UUID.fromString(row.get("uuid").getAsString()));
            require(entity!=null && entity.getBoundingBox().intersects(scope.bounds()),"missing entity");
            var data=TagParser.parseCompoundFully(row.get("nbt").getAsString());
            entity.load(TagValueInput.create(collector,level.registryAccess(),data));
            entity.tickCount=row.get("tickCount").getAsInt();
            var previous=row.getAsJsonArray("previous");
            entity.xo=previous.get(0).getAsDouble();entity.yo=previous.get(1).getAsDouble();entity.zo=previous.get(2).getAsDouble();
            setRandom(entity.getRandom(),row.getAsJsonObject("random"));
        }
        require(!collector.hasAnyProblems(),collector.getReport());
        var random=image.getAsJsonObject("random");
        setRandom(level.getRandom(),random);
        field(level,"randValue").setInt(level,random.get("randValue").getAsInt());
    }

    private static Field field(Object instance,String name) throws ReflectiveOperationException {
        for(Class<?> c=instance.getClass();c!=null;c=c.getSuperclass())try {
            Field f=c.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch(NoSuchFieldException ignored) {}
        throw new NoSuchFieldException(instance.getClass().getName()+"."+name);
    }
    private static JsonObject random(Object source) throws ReflectiveOperationException {
        var data=obj("type",source.getClass().getName());
        if(source instanceof net.minecraft.world.level.levelgen.XoroshiroRandomSource) {
            var rng=field(source,"randomNumberGenerator").get(source);
            for(String k:List.of("seedLo","seedHi"))data.addProperty(k,field(rng,k).getLong(rng));
        } else {
            var seed=field(source,"seed").get(source);
            data.addProperty("seed",((Number)seed).longValue());
        }
        var gaussian=field(source,"gaussianSource").get(source);
        data.addProperty("next",field(gaussian,"nextNextGaussian").getDouble(gaussian));
        data.addProperty("cached",field(gaussian,"haveNextNextGaussian").getBoolean(gaussian));
        return data;
    }
    private static void setRandom(Object source,JsonObject saved) throws ReflectiveOperationException,IOException {
        require(source.getClass().getName().equals(saved.get("type").getAsString()),"RNG type");
        if(saved.has("seed")) {
            var seed=field(source,"seed");
            long value=saved.get("seed").getAsLong();
            if(seed.get(source) instanceof AtomicLong v)v.set(value);else seed.setLong(source,value);
        } else {
            var rng=field(source,"randomNumberGenerator").get(source);
            for(String k:List.of("seedLo","seedHi"))field(rng,k).setLong(rng,saved.get(k).getAsLong());
        }
        var gaussian=field(source,"gaussianSource").get(source);
        field(gaussian,"nextNextGaussian").setDouble(gaussian,saved.get("next").getAsDouble());
        field(gaussian,"haveNextNextGaussian").setBoolean(gaussian,saved.get("cached").getAsBoolean());
    }
}
