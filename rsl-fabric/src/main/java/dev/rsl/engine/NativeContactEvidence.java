package dev.rsl.engine;

import com.google.gson.*;
import dev.rsl.core.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;

import java.util.*;

import static dev.rsl.core.Json.obj;

/** Observe the actual corridor after installation, without loading chunks or changing the world. */
final class NativeContactEvidence {
    private final List<Channel> channels=new ArrayList<>();
    private record Channel(MediumCorridor plan,ServerLevel level,List<BlockPos> world,JsonObject result) {}

    NativeContactEvidence(Blueprint bp,NativeWorlds worlds) {
        var checks=bp.metadata().getAsJsonArray("obligations");
        if(checks==null)return;
        var ports=MediumCorridor.terminals(bp);
        var seen=new HashSet<MediumCorridor>();
        for(var item:checks) {
            var plan=MediumCorridor.bind(ports,item.getAsJsonObject());
            if(plan==null || !seen.add(plan))continue;
            var layout=worlds.parts.get(plan.part());
            if(layout==null)continue;
            var start=layout.contacts.get(plan.from());
            var end=layout.contacts.get(plan.to());
            if(start==null && layout.ports.containsKey(plan.from()))start=NativeBlocks.blockPos(layout.ports.get(plan.from()).world());
            if(end==null && layout.ports.containsKey(plan.to()))end=NativeBlocks.blockPos(layout.ports.get(plan.to()).world());
            if(start==null || end==null)continue;
            var offset=NativeBlocks.pos(start).sub(plan.points().getFirst());
            var points=plan.points().stream().map(p->p.add(offset)).toList();
            if(!points.get(plan.receiver()).equals(NativeBlocks.pos(end)))continue;
            var row=obj("from",plan.from(),"to",plan.to(),"part",plan.part(),"medium",plan.medium(),
                    "connection",plan.connection(),"dimension",layout.level.dimension().identifier().toString(),
                    "world",points,"samples",0,"intervals",new JsonArray());
            channels.add(new Channel(plan,layout.level,points.stream().map(NativeBlocks::blockPos).toList(),row));
        }
    }

    void sample(int gt,String phase,List<JsonObject> records) {
        for(var channel:channels) {
            var cells=new JsonArray();
            for(var point:channel.world)cells.add(read(channel.level,point,channel.plan.medium()));
            var result=channel.result;
            var intervals=result.getAsJsonArray("intervals");
            if(intervals.isEmpty())records.add(result);
            result.addProperty("samples",result.get("samples").getAsInt()+1);
            var interval=intervals.isEmpty()?null:intervals.get(intervals.size()-1).getAsJsonObject();
            if(interval==null || !cells.equals(interval.get("cells"))) {
                interval=obj("gt",gt,"phase",phase,"cells",cells);
                intervals.add(interval);
            }
            interval.addProperty("throughGt",gt);
            interval.addProperty("throughPhase",phase);
        }
    }

    private static JsonObject read(ServerLevel level,BlockPos pos,String kind) {
        var chunk=NativeBlocks.resident(level,pos);
        if(chunk==null)return obj("loaded",false);
        var state=chunk.getBlockState(pos);
        var data=obj("loaded",true,"block",BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        switch(kind) {
            case "ITEM" -> {
                if(chunk.getBlockEntity(pos,LevelChunk.EntityCreationType.CHECK) instanceof Container container) {
                    data.add("stacks",Json.GSON.toJsonTree(InitialContents.inventory(level,container)));
                    data.addProperty("slots",container.getContainerSize());
                }
            }
            case "ENTITY" -> {
                var occupants=new JsonObject();
                for(var entity:level.getEntities((Entity)null,new AABB(pos)))if(entity.blockPosition().equals(pos))
                    occupants.addProperty(entity.getUUID().toString(),BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
                data.add("occupants",occupants);
            }
            case "FLUID" -> {
                var fluid=state.getFluidState();
                data.addProperty("fluid",BuiltInRegistries.FLUID.getKey(fluid.getType()).toString());
                data.addProperty("amount",fluid.getAmount());
                data.addProperty("source",fluid.isSource());
            }
            case "MECHANICAL" -> {
                var values=new TreeMap<String,String>();
                for(var property:state.getProperties())values.put(property.getName(),state.getValue(property).toString());
                data.add("state",Json.GSON.toJsonTree(values));
            }
            case "SPACE" -> data.addProperty("air",state.isAir());
        }
        return data;
    }
}
