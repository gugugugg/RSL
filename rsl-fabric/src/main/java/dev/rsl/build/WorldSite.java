package dev.rsl.build;

import com.google.gson.*;
import com.mojang.serialization.JsonOps;
import dev.rsl.build.BuildPlan.*;
import dev.rsl.core.*;
import dev.rsl.engine.NativeBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.*;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.*;

import java.util.*;

import static dev.rsl.build.BuildSession.require;
import static dev.rsl.engine.NativeBlocks.*;

final class WorldSite {
    final BuildSession session;
    final ServerPlayer player;
    final ServerLevel level;
    private final String dimension;

    WorldSite(BuildSession session) {
        this(session,session.player.level());
    }
    private WorldSite(BuildSession session,ServerLevel current) {
        this.session = session;
        player = session.player;
        level = current;
        dimension = level.dimension().identifier().toString();
    }

    WorldSite at(String dim) {
        if (!dimension.equals(dim)) for (var other:level.getServer().getAllLevels())
            if (other.dimension().identifier().toString().equals(dim)) return new WorldSite(session,other);
        return this;
    }

    boolean readable(String dim, Pos p) {
        var point = blockPos(p);
        return dimension.equals(dim) && level.isInWorldBounds(point) && level.getWorldBorder().isWithinBounds(point)
                && level.isLoaded(point) && player.mayInteract(level,point);
    }

    void requireAccess(Step s) {
        require(level==player.level() && readable(s.dimension(),s.pos()),"UNAVAILABLE","Protected, unloaded or different dimension: " + s.location());
        if (s.partner() != null) require(readable(s.dimension(),s.partner()),"UNAVAILABLE","Check paired cell " + s.partner());
        if (s.support() != null) require(readable(s.dimension(),s.support()),"UNAVAILABLE","Check support " + s.support());
        if (!session.creative())
            require(player.isWithinBlockInteractionRange(blockPos(s.pos()),0),"MOVE_CLOSER",s.location());
    }
    boolean locked(Step s) {
        var state=level.getBlockState(blockPos(s.pos()));
        return state.is(net.minecraft.world.level.block.Blocks.HOPPER)
            && !state.getValue(net.minecraft.world.level.block.HopperBlock.ENABLED);
    }

    void requireDependencies(Step s) {
        if (!s.data().has("dependsOn")) return;
        for(var id:s.data().getAsJsonArray("dependsOn")) {
            var parent=session.step(id.getAsInt());
            require(readable(parent.dimension(),parent.pos()),"UNAVAILABLE","Inspect prerequisite "+parent.index());
            var state=difference(parent,inspect(parent));
            require(state.equals("MATCH"),"DEPENDENCY_CHANGED","Step "+s.index()+" requires "+parent.index()+
                    " at "+parent.location()+" ("+state+")");
        }
    }

    boolean supportPresentOrPlanned(Step s) {
        if (s.data().has("dependsOn") && s.data().getAsJsonArray("dependsOn").asList().stream()
                .map(d->session.step(d.getAsInt())).anyMatch(p -> p.physical() && p.pos().equals(s.support()))) return true;
        var world=at(s.dimension());
        return world.readable(s.dimension(),s.support()) && !world.level.getBlockState(blockPos(s.support())).isAir();
    }
    void requireTravel(Step s) {
        var pos=s.travel();
        require(readable(s.dimension(),pos),"UNAVAILABLE","Check motion envelope at "+pos.key());
        var at=blockPos(pos);
        var state=level.getBlockState(at);
        if (state.isAir() || state.is(net.minecraft.world.level.block.Blocks.PISTON_HEAD)
                && level.getBlockState(blockPos(s.pos())).is(net.minecraft.world.level.block.Blocks.PISTON)) return;
        var planned=session.plan.design.steps().stream().filter(t->t.dimension().equals(s.dimension()) && t.pos().equals(pos)
                && (t.physical() || t.kind()==Kind.CLEAR)).findFirst();
        if (planned.isPresent() && (planned.get().kind()==Kind.CLEAR && session.plan.clear.contains(planned.get().index())
                || planned.get().physical() && state.getPistonPushReaction()!=net.minecraft.world.level.material.PushReaction.IMMOVEABLE)) return;
        throw new BuildSession.Pause("MOTION_BLOCKED",s.location()+" needs travel at "+pos.key()+" occupied by "+state);
    }
    Set<String> neighborFluid(Step s) {
        var result=new LinkedHashSet<String>();
        for(var direction:Direction.values()) {
            var p=blockPos(s.pos()).relative(direction);
            if (!readable(s.dimension(),pos(p))) continue;
            var fluid=level.getFluidState(p);
            if(!fluid.isEmpty() && fluid.createLegacyBlock().is(s.block().equals("minecraft:lava")?Blocks.LAVA:Blocks.WATER))
                result.add(s.dimension()+"@"+pos(p).key());
        }
        return result;
    }

    boolean supportsExternalEdit(Step step) {
        if (!step.physical()) return false;
        for (var d:Direction.values()) {
            var p=blockPos(step.pos()).relative(d);
            if (!readable(step.dimension(),pos(p))) continue;
            var state=level.getBlockState(p);
            if (state.isAir()) continue;
            var id=BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
            var properties=new TreeMap<String,String>();
            for (var key:state.getProperties()) properties.put(key.getName(),value(state,key));
            if (session.profile.supportOffset(id,properties).map(pos(p)::add).filter(step.pos()::equals).isPresent()
                    && !pos(p).equals(step.partner())) return true;
        }
        return false;
    }

    static <T extends Comparable<T>> String value(BlockState state, Property<T> prop) {
        return prop.getName(state.getValue(prop));
    }
    static Map<String,String> stable(String block, Map<String,String> in) {
        var result = new TreeMap<>(in);
        result.keySet().removeIf(k->!BuildPlan.stableSetting(block,k));
        return result;
    }

    static JsonObject block(String id, Map<String,String> values) {
        return Json.obj("id",id,"state",stable(id,values));
    }
    static JsonObject block(BlockState b) {
        var fields = new TreeMap<String,String>();
        for (var prop : b.getProperties()) fields.put(prop.getName(),value(b,prop));
        return block(b.isAir() ? Blueprint.AIR : BuiltInRegistries.BLOCK.getKey(b.getBlock()).toString(),fields);
    }
    static BlockState decodeSnapshot(JsonObject snapshot) {
        var fields = new TreeMap<String,String>();
        snapshot.getAsJsonObject("state").entrySet().forEach(e -> fields.put(e.getKey(),e.getValue().getAsString()));
        return NativeBlocks.decode(snapshot.get("id").getAsString(),fields);
    }
    static CompoundTag nbt(JsonObject object) {
        if (!object.has("nbt")) return new CompoundTag();
        var data=object.getAsJsonObject("nbt").deepCopy();
        if (object.has("world")) for (var key:List.of("velocity","yaw","pitch")) data.remove(key);
        if (object.has("world") && "minecraft:item".equals(object.get("id").getAsString())) data.remove("Item");
        return (CompoundTag) JsonOps.INSTANCE.convertTo(NbtOps.INSTANCE,data);
    }
    static boolean nbtMatches(JsonObject wanted, CompoundTag actual) {
        return !wanted.has("nbt") || NbtUtils.compareNbt(nbt(wanted),actual,true);
    }
    JsonObject stack(ItemStack stack) {
        if (stack.isEmpty()) return new JsonObject();
        return ItemStack.CODEC.encodeStart(level.registryAccess().createSerializationContext(JsonOps.INSTANCE),stack)
                .getOrThrow().getAsJsonObject();
    }
    ItemStack decodeStack(JsonObject stack) {
        if (stack.isEmpty()) return ItemStack.EMPTY;
        return ItemStack.CODEC.parse(level.registryAccess().createSerializationContext(JsonOps.INSTANCE),stack).getOrThrow();
    }
    ItemStack desired(Step step) {
        if (step.kind() == Kind.SLOT) return decodeStack(step.data());
        if (step.item() == null) return ItemStack.EMPTY;
        return new ItemStack(BuiltInRegistries.ITEM.getOptional(Identifier.parse(step.item())).orElseThrow(),step.cost());
    }

    BaseContainerBlockEntity container(Pos at) {
        BlockPos pos = blockPos(at);
        if (!(level.getBlockEntity(pos) instanceof BaseContainerBlockEntity c)) return null;
        if (c instanceof RandomizableContainerBlockEntity r && r.getLootTable() != null) return null;
        if (!c.canOpen(player)) return null;
        if (c.getBlockState().getBlock() instanceof ChestBlock && ChestBlock.isChestBlockedAt(level,pos)) return null;
        if (!session.creative() && !c.stillValid(player)) return null;
        return c;
    }
    Container supply(BuildSession.Source source) {
        require(readable(source.dimension(),source.pos()),"UNAVAILABLE","Stock source is not available");
        require(player.isWithinBlockInteractionRange(blockPos(source.pos()),0),"MOVE_CLOSER","Move closer to supply");
        var box = container(source.pos());
        require(box != null && box.stillValid(player),"FORBIDDEN","Cannot access supply inventory");
        return box;
    }

    /** Suggest a distinct empty backpack slot for each incompatible stack, without moving it. */
    void migrations(Step step, JsonObject actual, JsonArray rows, Deque<Integer> free) {
        if (!dimension.equals(step.dimension())) {
            var other=at(step.dimension());
            if (other!=this) other.migrations(step,actual,rows,free);
            return;
        }
        var c = container(step.pos());
        if (c == null) return;
        boolean same = step.block().equals(actual.get("id").getAsString());
        var slots = new LinkedHashMap<Integer,ItemStack>();
        var keep=new HashSet<Integer>();
        if (same && step.data().has("blockEntity")) {
            var host = step.data().getAsJsonObject("blockEntity");
            var init=host.getAsJsonObject("initialization");
            if (init!=null && init.has("keepExisting"))
                for (var n:init.getAsJsonArray("keepExisting")) keep.add(n.getAsInt());
            if (host.has("inventory")) for (var item : host.getAsJsonArray("inventory"))
                slots.put(item.getAsJsonObject().get("slot").getAsInt(),decodeStack(item.getAsJsonObject()));
        }
        for (int i=0;i<c.getContainerSize();i++) {
            ItemStack existing = c.getItem(i);
            if (existing.isEmpty() || keep.contains(i)) continue;
            ItemStack target = slots.get(i);
            int surplus = existing.getCount();
            if (target != null && ItemStack.isSameItemSameComponents(existing,target)) surplus -= target.getCount();
            if (surplus <= 0) continue;
            int destination=-1;
            for (var e:slots.entrySet()) if (ItemStack.isSameItemSameComponents(e.getValue(),existing)) {
                var other=c.getItem(e.getKey());
                if (other.isEmpty() || ItemStack.isSameItemSameComponents(existing,other)
                        && other.getCount()<e.getValue().getCount()) { destination=e.getKey(); break; }
            }
            String reason=target!=null && ItemStack.isSameItemSameComponents(existing,target) ? "SURPLUS"
                    : destination>=0 ? "WRONG_SLOT" : target!=null && target.is(existing.getItem()) ? "COMPONENTS" : "FOREIGN";
            rows.add(Json.obj("step",step.index(),"from",step.location(),"slot",i,"reason",reason,
                    "item",BuiltInRegistries.ITEM.getKey(existing.getItem()).toString(),"count",surplus,
                    "actual",stack(existing),"expected",target==null?null:stack(target),
                    "destination",destination>=0?"slot["+destination+"]":free.isEmpty() ? "NEEDS_SPACE" : "backpack["+free.removeFirst()+"]"));
        }
    }

    Map<Materials.Item,Integer> inventory(boolean shared) {
        var items = new HashMap<Materials.Item,Integer>();
        if (!shared) add(items,player.getInventory(),36);
        else if (session.plan.supply != null && session.any("stock")) {
            try {
                var source = supply(session.plan.supply);
                add(items,source,source.getContainerSize());
            } catch (BuildSession.Pause unavailable) {
                // Unavailable boxes cannot offset the player's material requirements.
            }
        }
        return items;
    }
    private void add(Map<Materials.Item,Integer> items, Container c, int size) {
        for (int i = 0; i < size; i++) {
            var stack = c.getItem(i);
            if (stack.isEmpty() || !c.canTakeItem(player.getInventory(),i,stack)) continue;
            String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            var components = stack(stack).getAsJsonObject("components");
            int available=session.occupancy.available(null,c!=player.getInventory(),i,stack.getCount());
            if (available>0) items.merge(new Materials.Item(id,components),available,Integer::sum);
        }
    }
    static Vec3 worldPoint(Step step) {
        var p = step.data().getAsJsonArray("world");
        return new Vec3(p.get(0).getAsDouble(),p.get(1).getAsDouble(),p.get(2).getAsDouble());
    }
    List<Entity> nearby(Step step) {
        Vec3 p = worldPoint(step);
        double radius = step.data().has("tolerance") ? step.data().get("tolerance").getAsDouble() : 0.5;
        return level.getEntities((Entity) null, new AABB(p,p).inflate(radius), e -> e.isAlive() &&
                BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString().equals(step.block()) &&
                e.position().distanceToSqr(p) <= radius * radius);
    }
    Entity entity(Step s, UUID uuid) {
        if (!readable(s.dimension(),s.pos())) return null;
        return nearby(s).stream().filter(e -> e.getUUID().equals(uuid)).findFirst().orElse(null);
    }

    JsonObject inspect(Step s) {
        var remote=at(s.dimension());
        if (remote!=this) return remote.inspect(s);
        if (!readable(s.dimension(),s.pos())) return Json.obj("unknown","unavailable");
        BlockPos at = blockPos(s.pos());
        if (s.kind() == Kind.ENTITY) {
            if (!level.areEntitiesActuallyLoadedAndTicking(net.minecraft.world.level.ChunkPos.unpack(
                    net.minecraft.world.level.ChunkPos.pack(at)))) return Json.obj("unknown","entity chunk unavailable");
            var bound = session.plan.bindings.get(s.index());
            var built = session.ledger.completed().get(s.index());
            if (built != null && built.actual().has("uuid")) bound = UUID.fromString(built.actual().get("uuid").getAsString());
            var candidates = nearby(s);
            for (Entity e : candidates) if (e.getUUID().equals(bound)) return describe(s,e);
            var taken = new HashSet<>(session.plan.bindings.values());
            for (var e : session.ledger.completed().values()) if (e.actual().has("uuid"))
                taken.add(UUID.fromString(e.actual().get("uuid").getAsString()));
            var free = candidates.stream().map(Entity::getUUID).filter(id -> !taken.contains(id)).toList();
            if (bound != null) return Json.obj("missingBinding",bound);
            return free.isEmpty() ? new JsonObject() : Json.obj("unbound",free);
        }
        if (s.kind() == Kind.SLOT) {
            if (level.getBlockState(at).isAir()) return Json.obj("waiting",true);
            var c = container(s.pos());
            if (c == null || s.slot() < 0 || s.slot() >= c.getContainerSize()) return Json.obj("unknown","container");
            return Json.obj("slot",s.slot(),"stack",stack(c.getItem(s.slot())));
        }
        JsonObject result = block(level.getBlockState(at));
        var be = level.getBlockEntity(at);
        if (be != null) {
            var saved = be.saveWithoutMetadata(level.registryAccess());
            result.addProperty("blockEntity",BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType()).toString());
            result.addProperty("config",saved.toString());
            if (s.data().has("blockEntity")) {
                var wanted = s.data().getAsJsonObject("blockEntity");
                var init=wanted.getAsJsonObject("initialization");
                if (init!=null && init.has("keepExisting") && !init.getAsJsonArray("keepExisting").isEmpty()) {
                    var c=container(s.pos());
                    if (c==null) return Json.obj("unknown","Cannot read preserved slots");
                    var kept=new JsonObject();
                    for (var value:init.getAsJsonArray("keepExisting")) {
                        int index=value.getAsInt();
                        if (index<0 || index>=c.getContainerSize()) return Json.obj("unknown","Preserved slot outside container");
                        kept.add(Integer.toString(index),stack(c.getItem(index)));
                    }
                    result.add("kept",kept);
                }
                if (!nbtMatches(wanted,saved) || (wanted.has("id") && !wanted.get("id").equals(result.get("blockEntity"))))
                    result.addProperty("configurationMismatch",true);
            }
        }
        return result;
    }

    JsonObject describe(Step s,Entity e) {
        var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING,level.registryAccess());
        e.saveWithoutId(output);
        var nbt=s.data().getAsJsonObject("nbt");
        boolean matches=nbtMatches(s.data(),output.buildResult());
        if (e instanceof net.minecraft.world.entity.item.ItemEntity item && nbt!=null && nbt.has("Item"))
            matches&=ItemStack.matches(item.getItem(),decodeStack(nbt.getAsJsonObject("Item")));
        if (nbt!=null) {
            if (nbt.has("velocity")) {
                var v=nbt.getAsJsonObject("velocity");
                matches&=e.getDeltaMovement().distanceToSqr(v.get("x").getAsDouble(),v.get("y").getAsDouble(),v.get("z").getAsDouble())<1.0e-10;
            }
            if (nbt.has("yaw")) matches&=Math.abs(net.minecraft.util.Mth.wrapDegrees(e.getYRot()-nbt.get("yaw").getAsFloat()))<0.001;
            if (nbt.has("pitch")) matches&=Math.abs(e.getXRot()-nbt.get("pitch").getAsFloat())<0.001;
        }
        if (s.data().has("size") && e instanceof net.minecraft.world.entity.monster.cubemob.Slime slime)
            matches&=s.data().get("size").getAsInt()==slime.getSize();
        if (s.data().has("inventory")) {
            if (!(e instanceof Container c)) matches=false;
            else {
                var assigned = new HashSet<Integer>();
                for (var row:s.data().getAsJsonArray("inventory")) {
                    var desired=row.getAsJsonObject();
                    int index=desired.get("slot").getAsInt();
                    assigned.add(index);
                    matches&=index>=0 && index<c.getContainerSize() && ItemStack.matches(c.getItem(index),decodeStack(desired));
                }
                var init=s.data().getAsJsonObject("initialization");
                if (init!=null && init.has("keepExisting"))
                    for (var n:init.getAsJsonArray("keepExisting")) assigned.add(n.getAsInt());
                for (int n=0;n<c.getContainerSize();n++) if (!assigned.contains(n) && !c.getItem(n).isEmpty()) matches=false;
            }
        }
        return Json.obj("uuid",e.getUUID(),"matches",matches);
    }

    JsonObject physicalState(Step s,JsonObject actual) {
        if (!actual.has("uuid")) return actual;
        var e=at(s.dimension()).entity(s,UUID.fromString(actual.get("uuid").getAsString()));
        if (e==null) return actual;
        var v=e.getDeltaMovement();
        var state=Json.obj("uuid",e.getUUID(),"position",List.of(e.getX(),e.getY(),e.getZ()),
                "yaw",e.getYRot(),"pitch",e.getXRot(),"velocity",List.of(v.x,v.y,v.z),"matches",actual.get("matches"));
        if (e instanceof net.minecraft.world.entity.item.ItemEntity item) state.add("item",stack(item.getItem()));
        if (e instanceof Container c) {
            var items=new JsonArray();
            for (int n=0;n<c.getContainerSize();n++) if (!c.getItem(n).isEmpty()) {
                var item=stack(c.getItem(n));
                item.addProperty("slot",n);
                items.add(item);
            }
            state.add("inventory",items);
        }
        return state;
    }

    String difference(Step s, JsonObject now) {
        if (now.has("unknown")) return "UNKNOWN";
        if (s.kind() == Kind.ENTITY) {
            if (now.has("matches")) return now.get("matches").getAsBoolean() ? "MATCH" : "STATE";
            return now.has("unbound") ? "BIND_REQUIRED" : now.has("missingBinding") ? "MISSING_BOUND" : "MISSING";
        }
        if (s.kind() == Kind.SLOT) {
            if (now.has("waiting")) return "DEFERRED";
            ItemStack actual = decodeStack(now.getAsJsonObject("stack"));
            ItemStack target = desired(s);
            if (actual.isEmpty()) return "MISSING";
            if (!ItemStack.isSameItemSameComponents(actual,target)) return "MIGRATE";
            if (actual.getCount() > s.cost()) return "SURPLUS";
            return actual.getCount() == s.cost() ? "MATCH" : "SHORT";
        }
        if (s.kind() == Kind.TEMP && removed(s)) return "MATCH";
        boolean air = Blueprint.AIR.equals(now.get("id").getAsString());
        if (s.kind()==Kind.CLEAR && "minecraft:nether_portal".equals(now.get("id").getAsString())
                && session.links.interior(s)) return "MATCH";
        if (!s.physical()) return air ? "MATCH" : "OCCUPIED";
        if (air) return "MISSING";
        if (!s.block().equals(now.get("id").getAsString())) return "OCCUPIED";
        if (now.has("kept") && session.plan.preservedSlots.containsKey(s.index())
                && !session.plan.preservedSlots.get(s.index()).equals(now.get("kept"))) return "PRESERVED_SLOT_CHANGED";
        if (now.has("configurationMismatch")) return "CONFIGURATION";
        return now.get("state").equals(block(s.block(),s.state()).get("state")) ? "MATCH" : "STATE";
    }
    private boolean removed(Step s) {
        return session.ledger.completed().values().stream().anyMatch(e -> e.intent().location().equals(s.location())
                && session.step(e.intent().step()).kind() == Kind.REMOVE_TEMP);
    }
    int needed(Step s, JsonObject now) {
        if (s.kind() == Kind.SLOT && now.has("stack")) {
            ItemStack actual = decodeStack(now.getAsJsonObject("stack"));
            if (ItemStack.isSameItemSameComponents(actual,desired(s))) return Math.max(0,s.cost()-actual.getCount());
        }
        if (s.physical() && now.has("id") && s.block().equals(now.get("id").getAsString())) return 0;
        return s.cost();
    }

    BlockHitResult face(Step s, boolean targetItself) {
        BlockPos target = blockPos(s.pos());
        Vec3 eye = player.getEyePosition();
        for (Direction d : Direction.values()) {
            BlockPos base = targetItself ? target : target.relative(d.getOpposite());
            if (!readable(s.dimension(),pos(base)) || !player.isWithinBlockInteractionRange(base,0)) continue;
            if (level.getBlockState(base).isAir()) continue;
            Vec3 point = Vec3.atCenterOf(base).add(d.getUnitVec3().scale(0.4999));
            if (eye.distanceTo(point) > player.blockInteractionRange()) continue;
            var hit = level.clip(new ClipContext(eye,point,ClipContext.Block.OUTLINE,
                    targetItself && s.fluid()?ClipContext.Fluid.SOURCE_ONLY:ClipContext.Fluid.NONE,player));
            if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(base) && (targetItself || hit.getDirection() == d))
                return hit;
        }
        return null;
    }

    JsonObject hint(Step s, String difference) {
        boolean available=!difference.equals("UNKNOWN") && dimension.equals(s.dimension());
        var hit = available ? face(s,!difference.equals("MISSING") || s.kind() == Kind.SLOT) : null;
        Pos stand = !available?null:hit == null ? reachableStand(s) : pos(player.blockPosition());
        int clicks = s.kind() == Kind.SLOT ? 1 : s.cost();
        if (s.block().equals("minecraft:repeater")) clicks += Integer.parseInt(s.state().get("delay")) - 1;
        if ("subtract".equals(s.state().get("mode"))) clicks++;
        if ("minecraft:lever".equals(s.block()) && "true".equals(s.state().get("powered"))) clicks++;
        if ("STATE".equals(difference) && dimension.equals(s.dimension())) {
            var current=level.getBlockState(blockPos(s.pos()));
            if (current.is(net.minecraft.world.level.block.Blocks.REPEATER))
                clicks=Math.floorMod(Integer.parseInt(s.state().get("delay"))-current.getValue(net.minecraft.world.level.block.RepeaterBlock.DELAY),4);
            else if (s.block().equals("minecraft:lever") || s.block().equals("minecraft:comparator")) clicks=1;
        }
        String facing=s.state().get("facing");
        if (s.kind()==Kind.ENTITY) {
            var nbt=s.data().getAsJsonObject("nbt");
            if (nbt!=null && nbt.has("yaw")) facing=nbt.get("yaw").getAsString()+"°";
            if (difference.equals("BIND_REQUIRED")) clicks=0;
        }
        return Json.obj("step",s.index(),"kind",s.kind(),"part",s.part(),"world",s.pos(),"block",s.block(),"item",s.item(),
                "dimension",s.dimension(),"difference",difference,"stand",stand,
                "face",hit == null ? "find visible support" : hit.getDirection().getName(),
                "support",hit == null ? s.support() : pos(hit.getBlockPos()),
                "orientation",facing,"interactions",clicks);
    }
    private Pos reachableStand(Step s) {
        if (!dimension.equals(s.dimension())) return null;
        var dest=blockPos(s.pos());
        for (int r=1;r<=Math.ceil(player.blockInteractionRange());r++) for (int dy=-1;dy<=1;dy++)
            for (var dir:Direction.Plane.HORIZONTAL) {
                var feet=dest.relative(dir,r).offset(0,dy,0);
                if (!readable(dimension,pos(feet)) || !level.getBlockState(feet).isAir() ||
                        !level.getBlockState(feet.above()).isAir() || !level.getBlockState(feet.below()).isFaceSturdy(level,feet.below(),Direction.UP)) continue;
                var eye=Vec3.atBottomCenterOf(feet).add(0,player.getEyeHeight(),0);
                var aim=Vec3.atCenterOf(dest);
                if (eye.distanceTo(aim)>player.blockInteractionRange()) continue;
                var line=level.clip(new ClipContext(eye,aim,ClipContext.Block.OUTLINE,ClipContext.Fluid.NONE,player));
                if (line.getType()==HitResult.Type.MISS || line.getBlockPos().equals(dest)) return pos(feet);
            }
        return null;
    }
}
