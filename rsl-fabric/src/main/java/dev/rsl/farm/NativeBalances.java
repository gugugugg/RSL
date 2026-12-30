package dev.rsl.farm;

import com.google.gson.*;
import com.mojang.serialization.JsonOps;
import dev.rsl.core.*;
import dev.rsl.engine.NativeBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.*;
import static dev.rsl.core.Json.obj;

/** Draft.3. Each completed operation updates its physical slots before the next census.
 *  A residual difference is evidence of a missing observation, never a second transfer. */
abstract class NativeBalances extends InventoryCapture {
    record Site(ServerLevel level,BlockPos pos) {
        Site { pos=pos.immutable(); }
        String dimension() { return level.dimension().identifier().toString(); }
        LevelChunk chunk() { return level.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4); }
        BlockEntity resident() {
            var chunk=chunk();
            return chunk==null?null:chunk.getBlockEntity(pos,LevelChunk.EntityCreationType.CHECK);
        }
    }
    record Goods(String id,String components) {}
    record Held(Site site,String name,String instance,Goods goods,int n) {
        Held count(int value) { return new Held(site,name,instance,value>0?goods:null,value); }
        boolean same(Held other) {
            return other!=null && name.equals(other.name) && instance.equals(other.instance) && Objects.equals(goods,other.goods);
        }
        int gain(Held prior) { return n-(same(prior)?prior.n:0); }
        JsonObject image() {
            var row=obj("holder",name,"instance",instance,"count",n);
            if(goods!=null) {
                row.addProperty("item",goods.id);
                row.addProperty("components",goods.components);
            }
            if(!name.startsWith("fixture:")) {
                row.addProperty("dimension",site.dimension());
                row.add("world",Json.GSON.toJsonTree(NativeBlocks.pos(site.pos)));
            }
            return row;
        }
    }
    private record Life(BlockEntity object,String instance,JsonObject record) {}
    static final class Work {
        final int id;
        final String actor;
        private int step;
        Work(int id,String actor) { this.id=id; this.actor=actor; }
        void stamp(JsonObject row) {
            row.addProperty("operation",id);
            row.addProperty("step",++step);
            row.addProperty("actor",actor);
        }
    }
    final TrialHistory journal;
    final Map<Site,String> names=new LinkedHashMap<>();
    final Map<UUID,Entity> carriers=new LinkedHashMap<>();
    private final Map<UUID,JsonObject> carrierInventories=new LinkedHashMap<>();
    private final Collection<TrialHistory.Scope> spaces;
    private final Map<String,Held> balances=new LinkedHashMap<>();
    private final Map<Site,Life> lives=new HashMap<>();
    private final Map<UUID,Work> deaths=new HashMap<>();
    private final JsonArray instances=new JsonArray();
    private final Map<UUID,List<Double>> positions=new HashMap<>();
    private final Map<DataComponentPatch,String> components=new HashMap<>();
    private final Map<Site,JsonObject> unloaded=new HashMap<>();
    private final Map<String,JsonObject> unopened=new HashMap<>();
    private int serial,operation;

    NativeBalances(TrialHistory journal,Blueprint bp,Map<String,TrialHistory.Scope> scopes) {
        this.journal=journal;
        journal.current().add("containerInstances",instances);
        spaces=scopes.values();
        for(var c:bp.cells())if(c.material()) {
            var owner=scopes.get(c.part());
            var p=owner.world(c.pos());
            var site=new Site(owner.level(),p);
            if(site.resident() instanceof Container)names.putIfAbsent(site,owner.holder(p));
        }
        for(var tile:bp.blockEntities())if(tile.has("inventory")) {
            var owner=scopes.get(tile.has("part")?tile.get("part").getAsString():Blueprint.MAIN);
            var p=owner.world(Json.GSON.fromJson(tile.get("pos"),Pos.class));
            names.putIfAbsent(new Site(owner.level(),p),owner.holder(p));
        }
    }
    @Override void include(TrialHistory.Scope scope,Set<BlockPos> cells) {
        for(var p:cells) {
            var site=new Site(scope.level(),p);
            if(site.chunk()==null || site.resident() instanceof Container)names.putIfAbsent(site,scope.holder(p));
        }
    }
    static Site site(Entity e) { return new Site((ServerLevel)e.level(),e.blockPosition()); }
    static Site site(BlockEntity e) { return new Site((ServerLevel)e.getLevel(),e.getBlockPos()); }
    static String loose(Entity e) { return "entity:"+e.getUUID(); }
    boolean inside(Entity e) {
        return carriers.containsKey(e.getUUID()) || spaces.stream().anyMatch(s->s.level()==e.level() && s.bounds().intersects(e.getBoundingBox()));
    }
    String name(Site site) {
        var pre=names.get(site);
        if(pre!=null)return pre;
        for(var space:spaces)if(site.level==space.level() && space.bounds().contains(net.minecraft.world.phys.Vec3.atCenterOf(site.pos)))
            return space.holder(site.pos);
        return "world:"+site.dimension()+"@"+site.pos.getX()+","+site.pos.getY()+","+site.pos.getZ();
    }
    String instance(Site site,BlockEntity obj) {
        String holder=names.computeIfAbsent(site,this::name);
        var live=lives.get(site);
        if(live==null || live.object!=obj) {
            if(live!=null)retire(site,"DIFFERENT_INSTANCE");
            String id=site.dimension()+"/"+holder+"/"+(++serial);
            var record=obj("instance",id,"holder",holder,"dimension",site.dimension(),"world",NativeBlocks.pos(site.pos),
                    "block",BuiltInRegistries.BLOCK.getKey(obj.getBlockState().getBlock()).toString());
            if(obj instanceof Container container)record.addProperty("slots",container.getContainerSize());
            for(var scope:spaces)if(scope.level()==site.level && scope.holder(site.pos).equals(holder)) {
                record.addProperty("part",scope.id());
                record.add("local",Json.GSON.toJsonTree(NativeBlocks.pos(site.pos).sub(scope.offset())));
                break;
            }
            journal.mark(record,"firstObserved");
            journal.mark(record,"lastObserved");
            instances.add(record);
            live=new Life(obj,id,record);
            lives.put(site,live);
        }
        return live.instance;
    }
    private void retire(Site site,String change) {
        var old=lives.remove(site);
        if(old==null)return;
        old.record.addProperty("endObservation",change);
        journal.mark(old.record,"changeObserved");
    }
    Goods type(ServerLevel level,ItemStack item) {
        if(item.isEmpty())return null;
        var patch=item.getComponentsPatch();
        String encoded=patch.isEmpty()?"{}":components.computeIfAbsent(patch,
                p->DataComponentPatch.CODEC.encodeStart(level.registryAccess().createSerializationContext(JsonOps.INSTANCE),p)
                        .getOrThrow().toString());
        return new Goods(BuiltInRegistries.ITEM.getKey(item.getItem()).toString(),encoded);
    }
    Held stack(Site site,String name,String instance,ItemStack item) {
        return new Held(site,name,instance,type(site.level,item),item.getCount());
    }
    Held entity(ItemEntity e) {
        carriers.put(e.getUUID(),e);
        return stack(site(e),loose(e),loose(e),e.isRemoved()?ItemStack.EMPTY:e.getItem());
    }
    Held slot(Container box,int slot) {
        if(box instanceof JoinedContainer pair) {
            var first=pair.rsl$first();
            int n=first.getContainerSize();
            return slot<n?slot(first,slot):slot(pair.rsl$second(),slot-n);
        }
        if(box instanceof BlockEntity block && block.getLevel() instanceof ServerLevel) {
            Site site=site(block);
            String instance=instance(site,block);
            return stack(site,name(site)+"#"+slot,instance,box.getItem(slot));
        }
        if(box instanceof Entity e && e.level() instanceof ServerLevel) {
            carriers.put(e.getUUID(),e);
            return stack(site(e),loose(e)+"#"+slot,loose(e),box.getItem(slot));
        }
        return null;
    }
    List<Held> slots(Container container) {
        var items=new ArrayList<Held>();
        for(int i=0;i<container.getContainerSize();i++) {
            var held=slot(container,i);
            if(held!=null)items.add(held);
        }
        return items;
    }
    Work work(String actor) { return new Work(++operation,actor); }
    void status(Work work,Site site,JsonObject row) {
        work.stamp(row);
        journal.operation(site.level,site.pos,row);
    }
    private void endpoint(JsonObject row,String side,Held item,int previous,int next) {
        row.addProperty(side,item.name);
        row.addProperty(side+"Instance",item.instance);
        if(!item.name.startsWith("fixture:")) {
            row.addProperty(side+"Dimension",item.site.dimension());
            row.add(side+"World",Json.GSON.toJsonTree(NativeBlocks.pos(item.site.pos)));
        }
        row.addProperty(side+"Before",previous);
        row.addProperty(side+"After",next);
    }
    private void update(Held item) {
        if(item.n==0)balances.remove(item.name);
        else balances.put(item.name,item);
    }
    private void flow(Work work,Site where,JsonObject row,Goods goods,int n) {
        work.stamp(row);
        row.addProperty("item",goods.id);
        row.addProperty("components",goods.components);
        row.addProperty("count",n);
        row.addProperty("result","OBSERVED");
        journal.flow(where.level,where.pos,row);
    }
    private void birth(Work work,Held item,int amount,JsonObject event) {
        endpoint(event,"to",item,item.n-amount,item.n);
        flow(work,item.site,event,item.goods,amount);
        update(item);
    }
    private void loss(Work work,Held prior,int amount,JsonObject event) {
        endpoint(event,"from",prior,prior.n,prior.n-amount);
        flow(work,prior.site,event,prior.goods,amount);
        update(prior.count(prior.n-amount));
    }
    /** Pre-images come from the actual call. A missed earlier mutation survives as a scoped gap. */
    void reconcile(Held observed) {
        if(observed==null)return;
        var prior=balances.get(observed.name);
        if(observed.same(prior) && observed.n==prior.n) {
            if(!prior.site.equals(observed.site))update(observed);
            return;
        }
        if(prior!=null) {
            int spent=prior.gain(observed);
            if(spent>0) {
                var row=obj("kind","remove","destinationUnknown",true);
                loss(work("census"),prior,spent,row);
                journal.gap("UNOBSERVED_DESTINATION",row);
            }
        }
        int added=observed.gain(prior);
        if(added>0) {
            var row=obj("kind","create","originUnknown",true);
            birth(work("census"),observed,added,row);
            journal.gap("UNOBSERVED_CREATION",row);
        }
    }
    /** Settle only the observed part of the source and destination changes. */
    boolean transfer(Work work,Held source,Held remaining,Held target,Held received,JsonObject row) {
        if(source==null || source.n==0 || received==null || received.n==0)return false;
        boolean sameSlot=source.name.equals(received.name);
        boolean convert="convert".equals(row.get("kind").getAsString());
        int spent=source.gain(remaining),added=received.gain(target);
        if(spent<=0 || added<=0 || (!convert && (!source.goods.equals(received.goods) || spent!=added))
                || sameSlot && !convert || !sameSlot && target!=null && target.n>0 && !target.same(received))return false;
        reconcile(source);
        boolean external=row.has("external") && row.get("external").getAsBoolean();
        if(!sameSlot && !external)reconcile(target==null?received.count(0):target);
        endpoint(row,"from",source,source.n,source.n-spent);
        endpoint(row,"to",received,received.n-added,received.n);
        if(convert) {
            row.addProperty("outputItem",received.goods.id);
            row.addProperty("outputComponents",received.goods.components);
            row.addProperty("outCount",added);
        }
        flow(work,received.site,row,source.goods,spent);
        update(source.count(source.n-spent));
        if(!external)update(received);
        return true;
    }
    void consume(Work work,Held source,int n,JsonObject row) {
        reconcile(source);
        loss(work,source,n,row);
    }
    void beginDeath(UUID source) { deaths.put(source,work("death")); }
    void settled(UUID source,JsonObject row) { deaths.remove(source).stamp(row); }
    @Override void dropped(ServerLevel level,ItemEntity e,String batch,UUID source) {
        Held received=entity(e);
        if(received.n>0)birth(deaths.get(source),received,received.n,obj("kind","drop","batch",batch,
                "source",source.toString(),"uuid",e.getStringUUID()));
    }
    static boolean hidden(Container container) {
        // getItem() would generate the loot and advance the server's random state.
        return container instanceof RandomizableContainer block && block.getLootTable()!=null ||
                container instanceof ContainerEntity entity && entity.getContainerLootTable()!=null;
    }
    private void add(Map<String,Held> snapshot,Container container,String holder) {
        if(hidden(container)) {
            journal.extend(unopened.computeIfAbsent(holder,
                    key->journal.gap("HOLDER_UNOPENED",obj("holder",key))));
            return;
        }
        unopened.remove(holder);
        for(int i=0;i<container.getContainerSize();i++)if(!container.getItem(i).isEmpty()) {
            var value=slot(container,i);
            if(value!=null)snapshot.put(value.name,value);
        }
    }
    private Map<String,Held> census() {
        var snapshot=new LinkedHashMap<String,Held>();
        for(var entry:names.entrySet()) {
            var site=entry.getKey();
            if(site.chunk()==null) {
                var gap=unloaded.computeIfAbsent(site,key->journal.gap("HOLDER_UNLOADED",obj("holder",entry.getValue(),
                        "world",NativeBlocks.pos(site.pos),"dimension",site.dimension())));
                journal.extend(gap);
                for(var prior:balances.values())if(prior.site.equals(site) && prior.name.startsWith(entry.getValue()+"#"))
                    snapshot.put(prior.name,prior);
                continue;
            }
            unloaded.remove(site);
            if(site.resident() instanceof Container box) {
                instance(site,(BlockEntity)box);
                journal.mark(lives.get(site).record,"lastObserved");
                add(snapshot,box,entry.getValue());
            } else retire(site,"HOLDER_ABSENT");
        }
        for(var space:spaces)
            for(var e:space.level().getEntities((Entity)null,space.bounds(),e->e instanceof ItemEntity || e instanceof Container))
                carriers.put(e.getUUID(),e);
        var ordered=new ArrayList<>(carriers.values());
        ordered.sort(Comparator.comparingInt(Entity::getId));
        for(var e:ordered) {
            if(e.isRemoved() || !(e.level() instanceof ServerLevel level))continue;
            if(e instanceof ItemEntity item && !item.getItem().isEmpty())snapshot.put(loose(e),entity(item));
            else if(e instanceof Container box) {
                var record=carrierInventories.computeIfAbsent(e.getUUID(),id->{
                    var row=obj("holder",loose(e),"slots",box.getContainerSize());
                    journal.mark(row,"firstObserved");
                    if(!journal.current().has("carrierInventories"))journal.current().add("carrierInventories",new JsonArray());
                    journal.current().getAsJsonArray("carrierInventories").add(row);
                    return row;
                });
                journal.mark(record,"lastObserved");
                add(snapshot,box,loose(e));
            }
            var v=e.getDeltaMovement();
            var state=List.of(e.getX(),e.getY(),e.getZ(),v.x,v.y,v.z);
            if(!state.equals(positions.put(e.getUUID(),state)))journal.motion(level,e,loose(e));
        }
        carriers.values().removeIf(Entity::isRemoved);
        positions.keySet().retainAll(carriers.keySet());
        return snapshot;
    }
    @Override void begin() {
        for(var item:census().values())birth(work("census"),item,item.n,obj("kind","initial"));
    }
    @Override void record() {
        var snapshot=census();
        for(var prior:List.copyOf(balances.values()))if(!snapshot.containsKey(prior.name))reconcile(prior.count(0));
        snapshot.values().forEach(this::reconcile);
    }
    @Override JsonArray snapshot() {
        var rows=new JsonArray();
        for(var entry:balances.values())if(!unloaded.containsKey(entry.site))rows.add(entry.image());
        return rows;
    }

    Held recorded(Site site,String holder,String instance,int slot,JsonArray list) {
        for(var element:list) {
            var row=element.getAsJsonObject();
            if(row.get("slot").getAsInt()!=slot)continue;
            var item=ItemStack.CODEC.parse(site.level.registryAccess().createSerializationContext(JsonOps.INSTANCE),row)
                    .getOrThrow();
            return stack(site,holder+"#"+slot,instance,item);
        }
        return new Held(site,holder+"#"+slot,instance,null,0);
    }
    @Override void injection(String alias,TrialHistory.Scope target,BlockPos pos,JsonObject row) {
        var level=target.level();
        var work=work("fixture");
        var site=new Site(level,pos);
        int requested=row.get("count").getAsInt(),accepted=0;
        var gains=new ArrayList<Held>();
        if(row.has("uuid")) {
            var e=level.getEntity(UUID.fromString(row.get("uuid").getAsString()));
            if(e instanceof ItemEntity item) {
                if("entity".equals(row.get("kind").getAsString()) && row.has("item") && row.getAsJsonObject("item").has("count"))
                    requested=row.getAsJsonObject("item").get("count").getAsInt();
                gains.add(entity(item));
            }
        } else {
            if(!row.has("holderUUID"))names.putIfAbsent(site,target.holder(pos));
            Object obj=row.has("holderUUID")?level.getEntity(UUID.fromString(row.get("holderUUID").getAsString())):site.resident();
            if(obj instanceof Container box)for(var item:slots(box)) {
                if(item.n==0 || !item.goods.id.equals(row.get("id").getAsString()))continue;
                int hash=item.name.lastIndexOf('#');
                var old=recorded(item.site,item.name.substring(0,hash),item.instance,Integer.parseInt(item.name.substring(hash+1)),
                        row.getAsJsonArray("before"));
                reconcile(old);
                if(item.gain(old)>0)gains.add(item);
            }
        }
        for(var item:gains) {
            int n=item.gain(balances.get(item.name));
            if(n<=0 || n>requested-accepted)continue;
            birth(work,item,n,obj("kind","inject","batch",alias,"requestSeq",row.get("requestSeq")));
            accepted+=n;
        }
        row.addProperty("operation",work.id);
        if(accepted!=requested)journal.gap("INJECTION_READBACK",obj("operation",work.id,"requested",requested,
                "accepted",accepted,"item",row.get("id"),"batch",alias));
    }
}
