package dev.rsl.engine;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.core.Scenario;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.AABB;

import java.io.IOException;
import java.util.*;

/** Operational injection and read-only observations refer to already transformed part-local cells. */
final class NativeSpace {
    private record Point(String part, Pos pos, BlockPos world) {}
    private final ServerLevel level;
    private final Map<String,Pos> offsets;
    private final List<Point> probes = new ArrayList<>();
    final List<JsonObject> injections = new ArrayList<>();
    Entity injectedEntity;
    final List<JsonObject> samples = new ArrayList<>();

    NativeSpace(ServerLevel level, Map<String,Pos> offsets, dev.rsl.core.Blueprint bp,Scenario plan, Collection<BlockPos> footprint) {
        this.level = level;
        this.offsets = offsets;
        if (plan.conditions().has("probes")) for (var e : plan.conditions().getAsJsonArray("probes")) {
            if(!offsets.containsKey(e.getAsJsonObject().get("part").getAsString()))continue;
            var p = point(e.getAsJsonObject());
            probes.add(p);
            footprint.add(p.world);
        }
        for (var trial : plan.trials()) for (var action : trial.actions()) {
            if (action.kind().equals("inject") && offsets.containsKey(action.data().get("part").getAsString()))
                footprint.add(point(dev.rsl.core.InjectionTarget.resolve(bp,action).data()).world);
        }
    }

    private Point point(JsonObject data) {
        var part = data.get("part").getAsString();
        var pos = Json.GSON.fromJson(data.get("pos"), Pos.class);
        return new Point(part, pos, NativeBlocks.blockPos(pos.add(offsets.get(part))));
    }

    void inject(InitialContents contents, String trial, Scenario.Action action) throws IOException {
        injectedEntity=null;
        var data = action.data();
        var p = point(data);
        if (!data.has("entityName") && !level.isLoaded(p.world)) throw new IOException("Injection into unloaded cell " + p);
        var kind = data.get("kind").getAsString();
        var event = Json.obj("trial", trial, "gt", action.gt(), "alias", action.port(), "part", p.part,
                "dimension",level.dimension().identifier().toString(),
                "pos", p.pos, "world", NativeBlocks.pos(p.world), "kind", kind, "id", data.get("id"));
        var at = Vec3.atBottomCenterOf(p.world);
        if (data.has("point")) {
            var point = data.getAsJsonObject("point");
            var origin = offsets.get(p.part);
            at = new Vec3(origin.x() + point.get("x").getAsDouble(), origin.y() + point.get("y").getAsDouble(),
                    origin.z() + point.get("z").getAsDouble());
            event.add("point", Json.GSON.toJsonTree(List.of(at.x, at.y, at.z)));
        }
        if (kind.equals("stack")) {
            var stack = InitialContents.stack(level, data);
            event.addProperty("count", stack.getCount());
            var holder=data.has("entityName")?contents.named(data.get("entityName").getAsString()):null;
            if(holder!=null) {
                event.add("entityName",data.get("entityName"));
                event.addProperty("holderUUID",holder.getUUID().toString());
                event.add("world",Json.GSON.toJsonTree(NativeBlocks.pos(holder.blockPosition())));
            }
            Object target=holder!=null?holder:level.getBlockEntity(p.world);
            if (target instanceof Container c) {
                event.add("before", Json.GSON.toJsonTree(InitialContents.inventory(level, c)));
                if(data.has("slot")) {
                    int slot=data.get("slot").getAsInt();
                    String id=holder==null?BuiltInRegistries.BLOCK.getKey(level.getBlockState(p.world).getBlock()).toString():
                            BuiltInRegistries.ENTITY_TYPE.getKey(holder.getType()).toString();
                    if(!id.equals(data.get("holderId").getAsString()) || slot<0 || slot>=c.getContainerSize())
                        throw new IOException("Wrong inventory holder: "+id+" slot "+slot);
                    var existing=c.getItem(slot);
                    if(!c.canPlaceItem(slot,stack) || !existing.isEmpty() &&
                            !net.minecraft.world.item.ItemStack.isSameItemSameComponents(existing,stack)
                            || existing.getCount()+stack.getCount()>c.getMaxStackSize(stack))
                        throw new IOException("Slot "+slot+" in "+id+" rejected "+stack);
                    var result=stack.copyWithCount(existing.getCount()+stack.getCount());
                    c.setItem(slot,result.copy());
                    if(!net.minecraft.world.item.ItemStack.matches(c.getItem(slot),result))
                        throw new IOException("Slot readback failed at "+p.world+" slot "+slot);
                    event.addProperty("slot",slot);
                    event.addProperty("holderId",id);
                } else {
                    var left=HopperBlockEntity.addItem(null,c,stack,null);
                    if(!left.isEmpty())throw new IOException("Container at "+p.world+" rejected "+left);
                }
                c.setChanged();
                if(holder==null)level.updateNeighbourForOutputSignal(p.world, level.getBlockState(p.world).getBlock());
                event.add("after", Json.GSON.toJsonTree(InitialContents.inventory(level, c)));
            } else {
                if(data.has("slot"))throw new IOException("No actual inventory at "+p.world);
                var item = new ItemEntity(level, at.x, at.y, at.z, stack, 0, 0, 0);
                dev.rsl.farm.TrialHistory.assign(item,action.port());
                if (!level.noCollision(item) || !level.addFreshEntity(item)) throw new IOException("Rejected item at " + p.world);
                contents.track(item);
                injectedEntity=item;
                event.add("item",InitialContents.readStack(level,item.getItem()));
                event.addProperty("uuid", item.getUUID().toString());
            }
        } else if (kind.equals("entity")) {
            var entity = contents.spawn(data, at,action.port());
            injectedEntity=entity;
            if(entity instanceof ItemEntity item)event.add("item",InitialContents.readStack(level,item.getItem()));
            event.addProperty("count", 1);
            event.addProperty("uuid", entity.getUUID().toString());
        } else throw new IOException("Unsupported injection " + kind);
        injections.add(event);
    }

    void sample(String trial, int gt, String phase) {
        read(trial,gt,phase,samples::add);
    }
    void read(String trial,int gt,String phase,java.util.function.Consumer<JsonObject> capture) {
        for (var p : probes) {
            var chunk = NativeBlocks.resident(level, p.world);
            var section=ChunkPos.unpack(ChunkPos.pack(p.world));
            var row = Json.obj("trial", trial, "gt", gt, "phase", phase, "part", p.part, "pos", p.pos,
                    "dimension",level.dimension().identifier().toString(),
                    "blockTicking",level.isPositionTickingWithEntitiesLoaded(section.pack()),
                    "entityTicking",level.areEntitiesActuallyLoadedAndTicking(section),
                    "world", NativeBlocks.pos(p.world), "loaded", chunk != null);
            if (chunk != null) {
                var state = chunk.getBlockState(p.world);
                var values = new TreeMap<String,String>();
                for (var prop : state.getProperties()) values.put(prop.getName(), state.getValue(prop).toString());
                row.addProperty("block", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
                row.add("state", Json.GSON.toJsonTree(values));
                var items = chunk.getBlockEntity(p.world, LevelChunk.EntityCreationType.CHECK) instanceof Container c
                        ? InitialContents.inventory(level,c) : List.<JsonObject>of();
                row.addProperty("quantity", items.stream().mapToInt(s -> s.get("count").getAsInt()).sum());
                row.add("stacks", Json.GSON.toJsonTree(items));
                var counts = new TreeMap<String,Integer>();
                for (var entity : level.getEntities((Entity)null, new AABB(p.world))) {
                    if (entity.blockPosition().equals(p.world)) {
                        counts.merge(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString(), 1, Integer::sum);
                    }
                }
                row.add("entityCounts", Json.GSON.toJsonTree(counts));
            }
            capture.accept(row);
        }
    }
}
