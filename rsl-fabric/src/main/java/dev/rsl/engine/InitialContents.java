package dev.rsl.engine;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.cubemob.Slime;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.AABB;

import java.io.IOException;
import java.util.*;

/** Install the declared inventory and entity records and read back their native values. */
final class InitialContents {
    private final ServerLevel level;
    private JsonObject request;
    private final Map<BlockPos, JsonObject> tiles = new LinkedHashMap<>();
    private final List<Map.Entry<Vec3,JsonObject>> entities = new ArrayList<>();
    private final List<UUID> spawned = new ArrayList<>();
    private final Map<String,Entity> named=new LinkedHashMap<>();
    private final Map<JsonObject,List<JsonObject>> retained = new IdentityHashMap<>();
    private final Map<JsonObject,Entity> associated = new IdentityHashMap<>();
    private final JsonObject deployment;
    private final Set<BlockPos> residentTiles=new HashSet<>();
    final List<JsonObject> keepExisting=new ArrayList<>();

    InitialContents(ServerLevel level, Blueprint bp, Map<String,Pos> offsets) {
        this.level = level;
        deployment=bp.metadata().getAsJsonObject("deploymentSnapshot");
        for (var entry : bp.blockEntities()) {
            var local = Json.GSON.fromJson(entry.get("pos"), Pos.class);
            var pos = NativeBlocks.blockPos(local.add(offsets.get(entry.get("part").getAsString())));
            if (tiles.put(pos, entry) != null) throw new IllegalArgumentException("Duplicate block data at " + pos);
        }
        for (var entry : bp.entities()) {
            var offset = offsets.get(entry.get("part").getAsString());
            var p = entry.getAsJsonObject("pos");
            entities.add(Map.entry(new Vec3(offset.x() + p.get("x").getAsDouble(), offset.y() + p.get("y").getAsDouble(),
                    offset.z() + p.get("z").getAsDouble()), entry));
        }
    }

    Collection<BlockPos> positions() {
        var result = new ArrayList<>(tiles.keySet());
        for (var e : entities) result.add(BlockPos.containing(e.getKey()));
        return result;
    }

    static ItemStack stack(ServerLevel level, JsonObject row) {
        return ItemStack.CODEC.parse(level.registryAccess().createSerializationContext(JsonOps.INSTANCE), row).getOrThrow();
    }
    static JsonObject readStack(ServerLevel level,ItemStack item) {
        if(item.isEmpty())return new JsonObject();
        var row=ItemStack.CODEC.encodeStart(level.registryAccess().createSerializationContext(JsonOps.INSTANCE),item)
                .getOrThrow().getAsJsonObject();
        row.addProperty("count",item.getCount());
        return row;
    }

    static List<JsonObject> inventory(ServerLevel level, Container container) {
        List<JsonObject> contents = new ArrayList<>();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var item = container.getItem(slot);
            if (item.isEmpty()) continue;
            var row=readStack(level,item);
            row.addProperty("slot", slot);
            contents.add(row);
        }
        return contents;
    }

    private JsonObject readSlot(Container holder,int slot) {
        return readStack(level,holder.getItem(slot));
    }
    private static Set<Integer> requested(JsonObject data) {
        var result=new LinkedHashSet<Integer>();
        var init=data.getAsJsonObject("initialization");
        if(init!=null && init.has("keepExisting"))
            init.getAsJsonArray("keepExisting").forEach(e->result.add(e.getAsInt()));
        return result;
    }

    /** Take the before image before the first block update. Existing stock is never discarded. */
    Set<BlockPos> before() throws IOException {
        var allowed=new LinkedHashSet<BlockPos>();
        if (deployment!=null) {
            residentTiles.clear();
            associated.clear();
            for (var p:tiles.keySet()) if (level.getBlockEntity(p)!=null) residentTiles.add(p);
        }
        for(var entry:tiles.entrySet()) {
            var data=entry.getValue();
            if(requested(data).isEmpty())continue;
            var p=entry.getKey();
            var local=Json.GSON.fromJson(data.get("pos"),Pos.class);
            var actual=BuiltInRegistries.BLOCK.getKey(level.getBlockState(p).getBlock()).toString();
            Container holder=null;
            if(actual.equals(data.get("id").getAsString()) && level.getBlockEntity(p) instanceof Container container) {
                allowed.add(p);
                holder=container;
            }
            snapshot(data,p,local,holder,null);
        }
        for(var entry:entities) {
            var data=entry.getValue();
            if(deployment==null && requested(data).isEmpty())continue;
            var location=entry.getKey();
            var p=BlockPos.containing(location);
            var local=data.getAsJsonObject("pos");
            var tile=BlockPos.containing(local.get("x").getAsDouble(),local.get("y").getAsDouble(),local.get("z").getAsDouble());
            var id=Identifier.parse(data.get("id").getAsString());
            var bindings=deployment==null?null:deployment.getAsJsonObject("entityBindings");
            var pinned=bindings!=null && data.has("name")?bindings.get(data.get("name").getAsString()):null;
            List<Entity> candidates;
            if (pinned!=null) {
                var existing=level.getEntity(UUID.fromString(pinned.getAsString()));
                if (existing==null || existing.isRemoved() || !BuiltInRegistries.ENTITY_TYPE.getKey(existing.getType()).equals(id)
                        || associated.containsValue(existing))
                    throw new IOException("DEPLOYMENT_ENTITY_MISSING "+id+" "+pinned);
                candidates=List.of(existing);
            } else candidates=level.getEntities((Entity)null,new AABB(p)).stream()
                    .filter(e->(deployment!=null || e instanceof Container) && BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).equals(id)
                            && e.position().equals(location) && !associated.containsValue(e)).toList();
            if(candidates.size()>1)throw new IOException("Ambiguous inventory at "+p+" for "+id);
            var target=candidates.isEmpty()?null:candidates.getFirst();
            if(target!=null)associated.put(data,target);
            if(requested(data).isEmpty())continue;
            snapshot(data,p,NativeBlocks.pos(tile),(Container)target,data.get("name").getAsString());
        }
        return allowed;
    }
    private void snapshot(JsonObject data,BlockPos p,Pos local,Container holder,String name) throws IOException {
        var slots=requested(data);
        for(int slot:slots) {
            var row=Json.obj("part",data.get("part"),"pos",local,"world",NativeBlocks.pos(p),
                    "dimension",level.dimension().identifier().toString(),"slot",slot,"id",data.get("id"),
                    "holderId",data.get("id"),"status","INCONCLUSIVE");
            if(name!=null)row.addProperty("entityName",name);
            if(holder!=null)row.add("before",readSlot(holder,slot));
            else row.addProperty("reason","NO_PREEXISTING_HOLDER");
            retained.computeIfAbsent(data,k->new ArrayList<>()).add(row);
            keepExisting.add(row);
        }
        if(holder==null)return;
        for(int i=0;i<holder.getContainerSize();i++) {
            if(slots.contains(i) || holder.getItem(i).isEmpty())continue;
            boolean matches=false;
            for(var wanted:data.getAsJsonArray("inventory")) {
                var row=wanted.getAsJsonObject();
                if(row.get("slot").getAsInt()==i && ItemStack.matches(stack(level,row),holder.getItem(i)))matches=true;
            }
            if(!matches)throw new IOException("Inventory migration required at "+p+" slot "+i+" for "+readSlot(holder,i));
        }
    }
    private void checkRetention(JsonObject data,Container holder) {
        for(var row:retained.getOrDefault(data,List.of())) {
            var installed=readSlot(holder,row.get("slot").getAsInt());
            row.add("installed",installed);
            if(row.has("before"))row.addProperty("status",installed.equals(row.get("before"))?"PASS":"ERROR");
        }
    }

    static void fill(ServerLevel level, Container container, JsonObject data) throws IOException {
        if (!data.has("inventory")) return;
        var seen = new HashSet<Integer>();
        for (var value : data.getAsJsonArray("inventory")) {
            var row = value.getAsJsonObject();
            int slot = row.get("slot").getAsInt();
            var stack = stack(level, row);
            if (!seen.add(slot) || slot < 0 || slot >= container.getContainerSize()
                    || !container.canPlaceItem(slot, stack) || stack.getCount() > container.getMaxStackSize(stack)) {
                throw new IOException("Invalid initial inventory slot " + row);
            }
            container.setItem(slot, stack.copy());
            if (!ItemStack.matches(stack, container.getItem(slot))) throw new IOException("Initial inventory mismatch " + row);
        }
        container.setChanged();
    }

    private static CompoundTag nbt(JsonObject data) {
        return data.has("nbt") ? (CompoundTag) JsonOps.INSTANCE.convertTo(NbtOps.INSTANCE, data.get("nbt")) : new CompoundTag();
    }
    static void overlay(ServerLevel world,BlockPos at,JsonObject patch) throws IOException {
        var tile=world.getBlockEntity(at);
        if(tile==null)throw new IOException("Overlay requires block entity at "+at);
        var issues=new ProblemReporter.Collector();
        var state=tile.saveWithoutMetadata(world.registryAccess()).merge(nbt(patch));
        tile.loadWithComponents(TagValueInput.create(issues,world.registryAccess(),state));
        if(issues.hasAnyProblems())throw new IOException("Invalid overlay at "+at+": "+issues.getReport());
        tile.setChanged();
        world.updateNeighbourForOutputSignal(at,tile.getBlockState().getBlock());
    }

    void identityPlan(JsonObject request) { this.request=request; }
    Entity spawn(JsonObject data, Vec3 at) throws IOException {
        return spawn(data,at,null);
    }

    Entity spawn(JsonObject data, Vec3 at,String alias) throws IOException {
        var id = Identifier.parse(data.get("id").getAsString());
        var type = BuiltInRegistries.ENTITY_TYPE.getOptional(id).orElseThrow();
        var entity = type.create(level, EntitySpawnReason.LOAD);
        if (entity == null) throw new IOException("Could not create " + id);
        var tag = nbt(data);
        var velocity = tag.getCompound("velocity");
        tag.remove("velocity");
        var yaw=tag.getFloat("yaw");
        var pitch=tag.getFloat("pitch");
        tag.remove("yaw");
        tag.remove("pitch");
        if (!tag.isEmpty()) {
            var issues = new ProblemReporter.Collector();
            var saved = TagValueOutput.createWithContext(issues, level.registryAccess());
            entity.saveWithoutId(saved);
            var uuid = entity.getUUID();
            entity.load(TagValueInput.create(issues, level.registryAccess(), saved.buildResult().merge(tag)));
            if (issues.hasAnyProblems()) throw new IOException("Initial entity: " + issues.getReport());
            entity.setUUID(uuid);
        }
        if (data.has("size") && entity instanceof Slime slime) slime.setSize(data.get("size").getAsInt(), true);
        entity.snapTo(at);
        yaw.ifPresent(entity::setYRot);
        pitch.ifPresent(entity::setXRot);
        velocity.ifPresent(v -> entity.setDeltaMovement(v.getDouble("x").orElseThrow(),
                v.getDouble("y").orElseThrow(), v.getDouble("z").orElseThrow()));
        if (entity instanceof Container c) fill(level, c, data);
        if(alias!=null)dev.rsl.farm.TrialHistory.assign(entity,alias);
        else if(request!=null && data.has("name"))dev.rsl.farm.TrialHistory.assign(entity,data.get("name").getAsString(),request);
        if (!level.noCollision(entity) || !level.addFreshEntity(entity)) {
            throw new IOException("Entity installation failed for " + id + " at " + at);
        }
        track(entity);
        return entity;
    }

    void track(Entity e) { spawned.add(e.getUUID()); }
    Entity named(String name) throws IOException {
        var initial=named.get(name);
        var current=initial==null?null:level.getEntity(initial.getUUID());
        if(current==null || current.isRemoved())throw new IOException("No resident entity for "+name);
        return current;
    }

    List<JsonObject> install() throws IOException {
        var result = new ArrayList<JsonObject>();
        var issues = new ProblemReporter.Collector();
        for (var tile : tiles.entrySet()) {
            var p = tile.getKey();
            var data = tile.getValue();
            var be = level.getBlockEntity(p);
            if (be == null) throw new IOException("Missing block entity at " + p);
            String type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType()).toString();
            String block = BuiltInRegistries.BLOCK.getKey(be.getBlockState().getBlock()).toString();
            String id = data.get("id").getAsString();
            if (!id.equals(type) && !id.equals(block)) throw new IOException("Unexpected block entity " + type + " at " + p);
            var tag = nbt(data);
            boolean resident=residentTiles.contains(p);
            if (!resident && !tag.isEmpty()) {
                var merged = be.saveWithoutMetadata(level.registryAccess()).merge(tag);
                be.loadWithComponents(TagValueInput.create(issues, level.registryAccess(), merged));
            }
            var observed = Json.obj("kind", "blockEntity", "world", NativeBlocks.pos(p), "id", type,
                    "dimension",level.dimension().identifier().toString(),"part",data.get("part"));
            if (deployment!=null) observed.addProperty("resident",resident);
            if (be instanceof Container container) {
                if (!resident) fill(level, container, data);
                checkRetention(data,container);
                observed.add("inventory", Json.GSON.toJsonTree(inventory(level, container)));
                level.updateNeighbourForOutputSignal(p, be.getBlockState().getBlock());
            } else if (data.has("inventory")) throw new IOException("Expected container at " + p);
            be.setChanged();
            result.add(observed);
        }
        for (var planned : entities) {
            var data = planned.getValue();
            var entity = associated.get(data);
            boolean resident=entity!=null && deployment!=null;
            if(entity==null)entity=spawn(data,planned.getKey());
            else if(!resident) fill(level,(Container)entity,data);
            if(data.has("name"))named.put(data.get("name").getAsString(),entity);
            var speed = entity.getDeltaMovement();
            var observed = Json.obj("kind", "entity", "id", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString(),
                    "dimension",level.dimension().identifier().toString(),"part",data.get("part"),
                    "name", data.get("name"), "uuid", entity.getUUID(), "world", List.of(entity.getX(),entity.getY(),entity.getZ()),
                    "velocity", List.of(speed.x,speed.y,speed.z),"yaw",entity.getYRot(),"pitch",entity.getXRot());
            if (deployment!=null) observed.addProperty("resident",resident);
            if (entity instanceof Container c) {
                checkRetention(data,c);
                observed.add("inventory", Json.GSON.toJsonTree(inventory(level, c)));
            }
            if(entity instanceof ItemEntity item)observed.add("item",readStack(level,item.getItem()));
            result.add(observed);
        }
        if (issues.hasAnyProblems()) throw new IOException("Initial contents: " + issues.getReport());
        return result;
    }

    void clear() {
        for (var id : spawned) {
            var e = level.getEntity(id);
            if (e != null) e.discard();
        }
        spawned.clear();
        for (var p : tiles.keySet()) if (level.getBlockEntity(p) instanceof Container c) c.clearContent();
    }
}
