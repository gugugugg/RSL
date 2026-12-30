package dev.rsl.farm;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.engine.NativeBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import java.util.*;
import static dev.rsl.core.Json.obj;

abstract class InventoryCapture {
    abstract void include(TrialHistory.Scope scope,Set<BlockPos> cells);
    abstract void begin();
    abstract void dropped(ServerLevel level,ItemEntity entity,String batch,UUID source);
    abstract void injection(String alias,TrialHistory.Scope target,BlockPos p,JsonObject row);
    abstract void record();
    abstract JsonArray snapshot();
}

/** The draft.2 census stays separate from action-level accounting. */
final class NativeInventory extends InventoryCapture {
    private record Site(ServerLevel level,BlockPos position) {}
    private record Stack(String item,String components) {}
    private record Slot(String name,Stack stack) {}
    private record Delta(Slot slot,int count) {}
    private final TrialHistory journal;
    private final Collection<TrialHistory.Scope> spaces;
    private final Map<Site,String> containers=new LinkedHashMap<>();
    private final Map<String,Site> locations=new HashMap<>();
    private final Map<UUID,Entity> carriers=new HashMap<>();
    private final Map<UUID,List<Double>> lastMotion=new HashMap<>();
    private Map<Slot,Integer> before=Map.of();
    private Map<Slot,Integer> cooking=Map.of();
    private boolean reading;
    private int unresolved;

    NativeInventory(TrialHistory journal,Blueprint bp,Map<String,TrialHistory.Scope> scopes) {
        this.journal=journal;
        spaces=scopes.values();
        for(var c:bp.cells())if(c.material()) {
            var owner=scopes.get(c.part());
            var p=owner.world(c.pos());
            containers.put(new Site(owner.level(),p),owner.holder(p));
        }
    }
    void include(TrialHistory.Scope scope,Set<BlockPos> cells) {
        for(var p:cells)containers.putIfAbsent(new Site(scope.level(),p),scope.holder(p));
    }
    private static boolean available(Site s) {
        int x=s.position.getX()>>4,z=s.position.getZ()>>4;
        return s.level.getChunkSource().hasChunk(x,z) && s.level.getChunkSource().getChunkNow(x,z)!=null;
    }
    private static Stack type(ItemStack stack) {
        return new Stack(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(),stack.getComponentsPatch().toString());
    }
    private static String loose(Entity item) { return "entity:"+item.getUUID(); }
    private void container(Map<Slot,Integer> snapshot,Site where,String name,Container container) {
        for(int i=0;i<container.getContainerSize();i++) {
            var stack=container.getItem(i);
            if(stack.isEmpty())continue;
            String slot=name+"#"+i;
            locations.put(slot,where);
            snapshot.put(new Slot(slot,type(stack)),stack.getCount());
        }
    }
    private Map<Slot,Integer> census() {
        var now=new LinkedHashMap<Slot,Integer>();
        for(var entry:containers.entrySet()) {
            var s=entry.getKey();
            if(!available(s)) {
                journal.gap("HOLDER_UNLOADED",new JsonPrimitive(entry.getValue()));
                continue;
            }
            if(s.level.getBlockEntity(s.position) instanceof Container box)container(now,s,entry.getValue(),box);
        }
        for(var space:spaces)
            for(var e:space.level().getEntities((Entity)null,space.bounds(),v->v instanceof ItemEntity || v instanceof Container))
                carriers.put(e.getUUID(),e);
        var ordered=new ArrayList<>(carriers.values());
        ordered.sort(Comparator.comparingInt(Entity::getId));
        for(var e:ordered) {
            if(e.isRemoved() || !(e.level() instanceof ServerLevel level))continue;
            var site=new Site(level,e.blockPosition());
            var name=loose(e);
            if(e instanceof ItemEntity item && !item.getItem().isEmpty()) {
                locations.put(name,site);
                now.put(new Slot(name,type(item.getItem())),item.getItem().getCount());
            } else if(e instanceof Container box)container(now,site,name,box);
            var v=e.getDeltaMovement();
            var state=List.of(e.getX(),e.getY(),e.getZ(),v.x,v.y,v.z);
            if(!state.equals(lastMotion.put(e.getUUID(),state)))journal.motion(level,e,name);
        }
        return now;
    }
    private void entry(String kind,Slot slot,int count,String alias,UUID source) {
        var s=locations.get(slot.name);
        var row=obj("kind",kind,"item",slot.stack.item,"components",slot.stack.components,"to",slot.name,"count",count);
        if(alias!=null)row.addProperty("batch",alias);
        if(source!=null)row.addProperty("source",source.toString());
        journal.flow(s.level,s.position,row);
    }
    private void movement(String from,String to,Slot endpoint,int count) {
        var s=locations.get(endpoint.name);
        journal.flow(s.level,s.position,obj("kind","move","from",from,"to",to,
                "item",endpoint.stack.item,"components",endpoint.stack.components,"count",count));
    }
    void begin() {
        containers.keySet().removeIf(s->available(s) && !(s.level.getBlockEntity(s.position) instanceof Container));
        before=census();
        before.forEach((slot,n)->entry("initial",slot,n,null,null));
    }
    void dropped(ServerLevel level,ItemEntity entity,String batch,UUID source) {
        var stack=entity.getItem();
        var slot=new Slot(loose(entity),type(stack));
        carriers.put(entity.getUUID(),entity);
        locations.put(slot.name,new Site(level,entity.blockPosition()));
        before.put(slot,stack.getCount());
        entry("drop",slot,stack.getCount(),batch,source);
    }
    void injection(String alias,TrialHistory.Scope target,BlockPos p,JsonObject row) {
        if(row.has("uuid") || row.has("holderUUID")) {
            var id=row.has("holderUUID")?row.get("holderUUID"):row.get("uuid");
            var e=target.level().getEntity(UUID.fromString(id.getAsString()));
            if(e!=null)carriers.put(e.getUUID(),e);
        } else containers.putIfAbsent(new Site(target.level(),p),target.holder(p));
        record(alias,row);
    }
    void record() { record(null,null); }

    // The vanilla cooking tick consumes one ingredient into the result slot.
    // Fuel changes belong to a separate source, even if both slots change in the same tick.
    void furnace(ServerLevel level,BlockPos position,Container furnace,boolean begin) {
        var site=new Site(level,position);
        String holder=containers.get(site);
        if(holder==null)return;
        var slots=new LinkedHashMap<Slot,Integer>();
        container(slots,site,holder,furnace);
        if(begin) {
            cooking=slots;
            return;
        }
        if(cooking.equals(slots))return;
        String block=BuiltInRegistries.BLOCK.getKey(level.getBlockState(position).getBlock()).toString();
        for(var entry:cooking.entrySet()) {
            Slot input=entry.getKey();
            int spent=entry.getValue()-slots.getOrDefault(input,0);
            if(spent!=1 || !Objects.equals(entry.getValue(),before.get(input)))continue;
            boolean fuel=input.name.equals(holder+"#1");
            if(!fuel && !input.name.equals(holder+"#0"))continue;
            String out=fuel?input.name:holder+"#2";
            var output=slots.keySet().stream().filter(s->s.name.equals(out) &&
                    slots.get(s)>cooking.getOrDefault(s,0)).findFirst().orElse(null);
            if(!fuel && output==null)continue;
            var event=obj("kind",output==null?"consume":"convert","from",input.name,
                    "item",input.stack.item,"components",input.stack.components,"count",spent,
                    "machine",block,"role",fuel?"fuel":"ingredient");
            if(output!=null) {
                if(!Objects.equals(before.get(output),cooking.get(output)))continue;
                event.addProperty("to",output.name);
                event.addProperty("outputItem",output.stack.item);
                event.addProperty("outCount",slots.get(output)-cooking.getOrDefault(output,0));
                event.addProperty("mapping","inherit");
                before.put(output,slots.get(output));
            }
            if(slots.containsKey(input))before.put(input,slots.get(input));else before.remove(input);
            journal.flow(level,position,event);
        }
        record();
    }
    private void record(String injected,JsonObject row) {
        if(reading)return;
        reading=true;
        try {
            var after=census();
            if(before.equals(after))return;
            var keys=new LinkedHashSet<>(before.keySet());
            keys.addAll(after.keySet());
            var losses=new LinkedHashMap<Stack,List<Delta>>();
            var gains=new LinkedHashMap<Stack,List<Delta>>();
            for(var slot:keys) {
                int diff=after.getOrDefault(slot,0)-before.getOrDefault(slot,0);
                if(diff==0)continue;
                (diff<0?losses:gains).computeIfAbsent(slot.stack,k->new ArrayList<>()).add(new Delta(slot,Math.abs(diff)));
            }
            var types=new LinkedHashSet<>(losses.keySet());
            types.addAll(gains.keySet());
            for(var stack:types) {
                var outgoing=losses.getOrDefault(stack,List.of());
                var incoming=gains.getOrDefault(stack,List.of());
                int spent=outgoing.stream().mapToInt(Delta::count).sum();
                int received=incoming.stream().mapToInt(Delta::count).sum();
                if(spent==0) {
                    boolean direct=injected!=null && row.get("id").getAsString().equals(stack.item)
                            && row.get("count").getAsInt()==received;
                    for(var d:incoming)entry(direct?"inject":"create",d.slot,d.count,direct?injected:null,null);
                    if(!direct)journal.gap("UNOBSERVED_CREATION",obj("item",stack.item,"count",received));
                } else if(received==0) {
                    for(var d:outgoing) {
                        var s=locations.get(d.slot.name);
                        boolean removed=false;
                        if(d.slot.name.startsWith("entity:") && !d.slot.name.contains("#")) {
                            var entity=carriers.get(UUID.fromString(d.slot.name.substring(7)));
                            removed=entity!=null && entity.isRemoved() && entity.getRemovalReason()!=null &&
                                    entity.getRemovalReason().shouldDestroy();
                        }
                        if(!removed)journal.gap("UNOBSERVED_DESTINATION",obj("from",d.slot.name,"count",d.count));
                        journal.flow(s.level,s.position,obj("kind",removed?"destroy":"remove",
                                "item",stack.item,"from",d.slot.name,"count",d.count));
                    }
                } else if(spent==received && outgoing.size()==1) {
                    for(var d:incoming)movement(outgoing.getFirst().slot.name,d.slot.name,d.slot,d.count);
                } else if(spent==received && incoming.size()==1) {
                    for(var d:outgoing)movement(d.slot.name,incoming.getFirst().slot.name,d.slot,d.count);
                } else {
                    // Simultaneous unobserved pairings share one transient pool. Never sort origins into destinations.
                    String pool="pool:"+(++unresolved);
                    for(var d:outgoing)movement(d.slot.name,pool,d.slot,d.count);
                    if(spent!=received) {
                        journal.gap("UNRESOLVED_TRANSFER",obj("item",stack.item,"out",spent,"in",received));
                        var s=locations.get(incoming.getFirst().slot.name);
                        journal.flow(s.level,s.position,obj("kind",spent>received?"remove":"create","item",stack.item,
                                spent>received?"from":"to",pool,"count",Math.abs(spent-received)));
                    }
                    for(var d:incoming)movement(pool,d.slot.name,d.slot,d.count);
                }
            }
            before=after;
            carriers.values().removeIf(Entity::isRemoved);
        } finally { reading=false; }
    }
    JsonArray snapshot() {
        var rows=new JsonArray();
        before.forEach((slot,n)->rows.add(obj("holder",slot.name,"item",slot.stack.item,
                "components",slot.stack.components,"count",n)));
        return rows;
    }
}
