package dev.rsl.farm;

import com.google.gson.JsonObject;
import dev.rsl.farm.NativeActions.Delivery;
import dev.rsl.farm.NativeBalances.*;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import java.util.*;

import static dev.rsl.core.Json.obj;
import static dev.rsl.farm.NativeBalances.*;

/** Reads the receiver vanilla actually picked. Looking it up again can select another
 *  minecart and consume random numbers. Slot gains are committed only when the caller
 *  has finished restoring any rejected units to the source. */
public final class NativeHoppers {
    private record Route(Site site,String from,String instance,String to) {}
    private static final class Attempt {
        final Work work;
        final String kind;
        final Container hopper;
        final Site site;
        final int queued;
        final List<Delivery> gains=new ArrayList<>();
        final List<JsonObject> offers=new ArrayList<>();
        Container source,receiver;
        ItemEntity loose;
        Held prior;
        int sourceSlot=-1;
        List<Held> candidates;
        boolean full;
        Attempt(Work work,String kind,Container hopper,Site site) {
            this.work=work; this.kind=kind; this.hopper=hopper; this.site=site;
            queued=hidden(hopper)?-1:quantity(hopper);
        }
    }
    private final NativeActions inventory;
    private final Map<Site,Route> routes=new LinkedHashMap<>();
    private final Map<Site,JsonObject> waits=new HashMap<>();
    private final Map<Site,Integer> reported=new HashMap<>();
    private final Set<Site> ticked=new HashSet<>();
    private final Deque<Attempt> active=new ArrayDeque<>();
    private Held priorSlot;
    private int preQueue;
    private boolean pushed;
    private int cooldown;
    NativeHoppers(NativeActions inventory) { this.inventory=inventory; }

    private static int quantity(Container c) {
        int count=0;
        for(int i=0;i<c.getContainerSize();i++)count+=c.getItem(i).getCount();
        return count;
    }
    private Site observed(Container container) {
        if(container instanceof BlockEntity block && block.getLevel() instanceof ServerLevel) {
            var where=site(block);
            if(inventory.names.containsKey(where))return where;
        }
        if(container instanceof Entity entity && entity.level() instanceof ServerLevel && inventory.inside(entity))
            return site(entity);
        return null;
    }
    private String holder(Container container) {
        if(container instanceof Entity e)return loose(e);
        if(container instanceof BlockEntity e && e.getLevel() instanceof ServerLevel)return inventory.name(site(e));
        return null;
    }
    private Route route(HopperBlockEntity hopper) {
        var location=site(hopper);
        var facing=hopper.getBlockState().getValue(HopperBlock.FACING);
        String target=inventory.name(new Site(location.level(),location.pos().relative(facing)));
        var route=new Route(location,inventory.name(location),inventory.instance(location,hopper),target);
        routes.put(location,route);
        return route;
    }
    void boundary(int gt,String phase) {
        if(phase.equals("post")) {
            // A later hopper or an external action can change a queue after its own update.
            for(var route:routes.values())if(route.site.resident() instanceof HopperBlockEntity hopper && !hidden(hopper)) {
                int current=quantity(hopper);
                if(Objects.equals(reported.put(route.site,current),current))continue;
                inventory.status(inventory.work("census"),route.site,obj("kind","hopperQueue",
                        "from",route.from,"fromInstance",route.instance,"to",route.to,
                        "queued",current,"result","SNAPSHOT"));
            }
            return;
        }
        if(gt==0) {
            for(var site:inventory.names.keySet())if(site.resident() instanceof HopperBlockEntity hopper)route(hopper);
            return;
        }
        for(var entry:List.copyOf(routes.entrySet())) {
            var site=entry.getKey();
            if(ticked.contains(site))continue;
            if(site.chunk()==null)waiting(entry.getValue(),"UNLOADED",-1,-1,-1,false);
            else if(site.resident() instanceof HopperBlockEntity hopper) {
                String reason=site.level().isPositionTickingWithEntitiesLoaded(ChunkPos.pack(site.pos()))?"UNKNOWN":"NOT_TICKING";
                int count=hidden(hopper)?-1:quantity(hopper);
                waiting(route(hopper),reason,count,count,-1,false);
            } else {
                routes.remove(site);
                waits.remove(site);
                reported.remove(site);
            }
        }
        ticked.clear();
    }
    private void waiting(Route route,String reason,int before,int now,int cooldown,boolean enabled) {
        int gt=inventory.journal.time();
        if(now<0)reported.remove(route.site);else reported.put(route.site,now);
        var previous=waits.get(route.site);
        if(previous!=null && previous.get("throughGt").getAsInt()==gt-1 &&
                previous.get("reason").getAsString().equals(reason) &&
                previous.get("fromInstance").getAsString().equals(route.instance) &&
                previous.get("to").getAsString().equals(route.to) &&
                (!previous.has("queued")?now<0:previous.get("queued").getAsInt()==now && before==now) &&
                (!previous.has("enabled") || enabled==previous.get("enabled").getAsBoolean())) {
            previous.addProperty("throughGt",gt);
            previous.addProperty("samples",previous.get("samples").getAsInt()+1);
            if(cooldown>=0)previous.addProperty("lastCooldown",cooldown);
            return;
        }
        var row=obj("kind","hopper","from",route.from,"fromInstance",route.instance,"to",route.to,
                "requested",0,"accepted",0,"attempted",false,"reason",reason,
                "result",reason.equals("RECEIVED")?"RECEIVED":"WAITING","throughGt",gt,"samples",1);
        if(cooldown>=0) {
            row.addProperty("cooldown",cooldown);
            row.addProperty("enabled",enabled);
        }
        if(now>=0) {
            row.addProperty("queuedBefore",before);
            row.addProperty("queued",now);
            row.addProperty("remaining",now);
        }
        inventory.status(inventory.work("hopper"),route.site,row);
        waits.put(route.site,row);
    }
    public void tick(HopperBlockEntity hopper,BlockState state,int observedCooldown,boolean begin) {
        var location=observed(hopper);
        if(location==null)return;
        if(begin) {
            ticked.add(location);
            pushed=false;
            preQueue=hidden(hopper)?-1:quantity(hopper);
            cooldown=Math.max(0,observedCooldown);
            return;
        }
        if(pushed || preQueue<0 || hidden(hopper))return;
        int current=quantity(hopper);
        boolean enabled=state.getValue(HopperBlock.ENABLED);
        String reason=cooldown>0?"COOLDOWN":!enabled?"LOCKED":preQueue>0?"UNKNOWN":current==0?"NO_INPUT":"RECEIVED";
        waiting(route(hopper),reason,preQueue,current,cooldown,enabled);
    }
    public void push(HopperBlockEntity hopper) {
        var location=observed(hopper);
        if(location==null)return;
        var attempt=new Attempt(inventory.work("hopper"),"hopper",hopper,location);
        attempt.source=hopper;
        if(!hidden(hopper))attempt.candidates=inventory.slots(hopper);
        active.push(attempt);
    }
    public void attached(HopperBlockEntity hopper,Container receiver) {
        if(!active.isEmpty() && active.peek().hopper==hopper)active.peek().receiver=receiver;
    }
    public void full(Container receiver,boolean full) {
        if(!active.isEmpty() && active.peek().receiver==receiver)active.peek().full=full;
    }
    public void pull(Container hopper,Container source,int slot) {
        var location=observed(hopper);
        if(location==null)return;
        var attempt=new Attempt(inventory.work("hopper"),"hopperPull",hopper,location);
        attempt.receiver=hopper;
        attempt.source=source;
        attempt.sourceSlot=slot;
        attempt.prior=inventory.slot(source,slot);
        active.push(attempt);
    }
    public void pickup(Container hopper,ItemEntity item) {
        if(item.isRemoved() || item.getItem().isEmpty())return;
        var location=observed(hopper);
        if(location==null)return;
        var attempt=new Attempt(inventory.work("hopper"),"hopperPickup",hopper,location);
        attempt.receiver=hopper;
        attempt.loose=item;
        attempt.prior=inventory.entity(item);
        active.push(attempt);
    }
    public void offer(Container from,Container to,ItemStack offered,Direction side) {
        if(active.isEmpty())return;
        var current=active.peek();
        if(current.receiver!=to || current.source!=from)return;
        // In the push path the source has already been decremented, but may be restored.
        if(current.candidates!=null)for(int i=0;i<current.candidates.size();i++) {
            var prior=current.candidates.get(i);
            if(prior.gain(inventory.slot(from,i))==1) {
                current.sourceSlot=i;
                current.prior=prior;
                break;
            }
        }
        var goods=inventory.type(current.site.level(),offered);
        if(goods==null)return;
        var row=obj("item",goods.id(),"components",goods.components(),"requested",offered.getCount(),"examined",0);
        if(current.prior!=null)row.addProperty("sourceSlot",current.prior.name());
        if(side!=null)row.addProperty("side",side.getSerializedName());
        current.offers.add(row);
    }
    public void returned(Container from,Container to,ItemStack remainder) {
        if(active.isEmpty())return;
        var current=active.peek();
        if(current.source!=from || current.receiver!=to || current.offers.isEmpty())return;
        var row=current.offers.getLast();
        row.addProperty("returned",remainder.getCount());
        row.addProperty("accepted",row.get("requested").getAsInt()-remainder.getCount());
    }
    public void receiving(Container to,int slot,boolean begin) {
        var attempt=active.peek();
        if(attempt==null?!inventory.inserting():attempt.receiver!=to)return;
        if(begin) {
            priorSlot=inventory.slot(to,slot);
            if(attempt!=null && !attempt.offers.isEmpty()) {
                var row=attempt.offers.getLast();
                row.addProperty("examined",row.get("examined").getAsInt()+1);
            }
            return;
        }
        if(priorSlot==null)return;
        var next=inventory.slot(to,slot);
        var delta=new Delivery(priorSlot,next);
        priorSlot=null;
        if(delta.accepted()<=0)return;
        if(attempt!=null)attempt.gains.add(delta);
        else inventory.inserted(delta);
    }
    public void done(Container hopper,String kind,boolean vanilla) {
        if(active.isEmpty() || active.peek().hopper!=hopper || !active.peek().kind.equals(kind))return;
        var attempt=active.pop();
        Held after=attempt.loose!=null?inventory.entity(attempt.loose):
                attempt.sourceSlot<0?null:inventory.slot(attempt.source,attempt.sourceSlot);
        int accepted=inventory.deliver(attempt.work,attempt.prior,after,attempt.gains,kind,false);
        boolean push=kind.equals("hopper");
        var row=obj("kind",kind,"returned",vanilla,"accepted",accepted,"attempted",true,"offers",attempt.offers);
        if(attempt.queued>=0)row.addProperty("queuedBefore",attempt.queued);
        if(!hidden(hopper))row.addProperty("queued",quantity(hopper));
        int requested=attempt.loose==null?1:attempt.prior.n();
        row.addProperty("requested",requested);
        row.addProperty("remaining",requested-accepted);
        if(push) {
            var route=route((HopperBlockEntity)hopper);
            waits.remove(route.site);
            pushed=true;
            if(row.has("queued"))reported.put(route.site,row.get("queued").getAsInt());
            else reported.remove(route.site);
            row.addProperty("from",route.from);
            row.addProperty("fromInstance",route.instance);
            row.addProperty("to",attempt.receiver instanceof Entity e?loose(e):route.to);
        } else {
            if(attempt.prior!=null)row.addProperty("from",attempt.prior.name());
            row.addProperty("to",holder(hopper));
        }
        if(attempt.prior!=null) {
            row.addProperty("sourceSlot",attempt.prior.name());
            row.addProperty("item",attempt.prior.goods().id());
            row.addProperty("components",attempt.prior.goods().components());
        }
        if(!attempt.gains.isEmpty())row.addProperty("recipientSlot",attempt.gains.getFirst().result().name());
        row.addProperty("result",accepted==requested?"ACCEPTED":accepted>0?"PARTIAL":"NOT_ACCEPTED");
        if(attempt.full) {
            row.addProperty("fullForFace",true);
            if(attempt.source instanceof HopperBlockEntity block)
                row.addProperty("receiverFace",block.getBlockState().getValue(HopperBlock.FACING).getOpposite().getSerializedName());
        }
        if(accepted<requested) {
            boolean rejected=attempt.full || attempt.offers.stream().anyMatch(offer->
                    offer.has("accepted") && offer.get("accepted").getAsInt()<offer.get("requested").getAsInt());
            String reason=attempt.receiver==null?"NO_RECEIVER":rejected?"RECEIVER_REJECTED":"UNKNOWN";
            row.addProperty("reason",reason);
        }
        if((vanilla || !attempt.gains.isEmpty()) && accepted==0)inventory.journal.gap("HOPPER_READBACK",row);
        inventory.status(attempt.work,attempt.site,row);
    }
}
