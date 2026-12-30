package dev.rsl.farm;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.engine.NativeBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.dispenser.BlockSource;
import net.minecraft.core.dispenser.DispenseBehavior;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.DispenserBlock;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;
import static dev.rsl.core.Json.obj;

/** The hooks observe vanilla before/after images and return values. They do not choose a slot,
 *  execute a recipe, change a component or perform a transfer on the server's behalf. */
public final class NativeActions extends NativeBalances {
    public final NativeHoppers hoppers;
    record Delivery(Held prior,Held result) {
        int accepted() { return result.gain(prior); }
    }
    private record Pair(Held first,Held second,boolean compatible) {}
    private record PlayerPickup(Held source,List<Held> before) {}
    private static final class Machine {
        final Work work;
        final Site site;
        final Container box;
        List<Held> before;
        final List<Delivery> outputs=new ArrayList<>();
        final JsonArray attempts=new JsonArray();
        int selected=-1;
        BlockPos target;
        JsonObject targetBefore;
        boolean ejecting;
        String success;
        Machine(Work work,Site site,Container box,List<Held> before) {
            this.work=work; this.site=site; this.box=box; this.before=before;
        }
    }
    private final Deque<Machine> machines=new ArrayDeque<>();
    private final Deque<Pair> merges=new ArrayDeque<>();
    private final Deque<PlayerPickup> pickups=new ArrayDeque<>();

    NativeActions(TrialHistory history, Blueprint bp, Map<String,TrialHistory.Scope> spaces) {
        super(history,bp,spaces);
        hoppers=new NativeHoppers(this);
    }

    void taken(ServerLevel level,BlockPos point,ServerPlayer player,JsonObject request) {
        var site=new Site(level,point);
        var block=site.resident();
        int slot=request.getAsJsonObject("request").get("slot").getAsInt();
        String actor=request.get("recipient").getAsString();
        String receiver=actor.equals("player")?"player:"+request.get("uuid").getAsString():"fixture:inventory";
        var recipientSite=player==null?site:site(player);
        var work=work(actor);
        request.addProperty("operation",work.id);
        String instance=instance(site,block);
        Held before=recorded(site,name(site),instance,slot,request.getAsJsonArray("before"));
        Held after=recorded(site,name(site),instance,slot,request.getAsJsonArray("after"));
        String outcome=request.get("outcome").getAsString();
        int accepted=0;
        var status=obj("kind","take","from",before.name(),"to",receiver,"result",outcome,"requested",1,
                "requestSeq",request.get("requestSeq"),"actionSeq",request.get("actionSeq"),
                "sourceBefore",before.image(),"sourceAfter",after.image());
        if(outcome.equals("TRANSFERRED")) {
            for(var el:request.getAsJsonArray("recipientAfter")) {
                int to=el.getAsJsonObject().get("slot").getAsInt();
                var prior=recorded(recipientSite,receiver,receiver,to,request.getAsJsonArray("recipientBefore"));
                var received=recorded(recipientSite,receiver,receiver,to,request.getAsJsonArray("recipientAfter"));
                if(received.gain(prior)!=1 || before.gain(after)!=1 || !Objects.equals(before.goods(),received.goods()))continue;
                var move=obj("kind","move","role","take","external",true,"requested",1,"accepted",1,
                        "remaining",after.n(),"requestSeq",request.get("requestSeq"),"actionSeq",request.get("actionSeq"));
                if(!transfer(work,before,after,prior,received,move))continue;
                status.addProperty("to",received.name());
                status.add("recipientBefore",prior.image());
                status.add("recipientAfter",received.image());
                accepted=1;
                break;
            }
            if(accepted==0)journal.gap("TAKE_READBACK",status);
        } else status.addProperty("reason",outcome);
        status.addProperty("accepted",accepted);
        status.addProperty("remaining",after.n());
        status(work,site,status);
    }

    public void merge(ItemEntity first,ItemEntity second,boolean begin) {
        if(begin) {
            if(!inside(first) && !inside(second))return;
            merges.push(new Pair(entity(first),entity(second),ItemStack.isSameItemSameComponents(first.getItem(),second.getItem())));
            return;
        }
        if(merges.isEmpty() || !merges.peek().first.name().equals(loose(first)))return;
        var prior=merges.pop();
        var a=entity(first);
        var b=entity(second);
        boolean intoFirst=a.gain(prior.first)>0;
        Held target=intoFirst?prior.first:prior.second,source=intoFirst?prior.second:prior.first;
        Held now=intoFirst?a:b,remains=intoFirst?b:a;
        var work=work("entity");
        int accepted=now.gain(target);
        boolean moved=accepted>0 && prior.compatible && transfer(work,source,remains,target,now,
                obj("kind","move","role","merge","survivor",now.name(),"remaining",remains.n(),"accepted",accepted));
        var row=obj("kind","merge","from",source.name(),"to",target.name(),"sourceBefore",source.image(),
                "sourceAfter",remains.image(),"targetBefore",target.image(),"targetAfter",now.image(),
                "sameComponents",prior.compatible,"accepted",moved?accepted:0,"remaining",remains.n(),
                "result",moved?"MERGED":"NOT_MERGED");
        if(moved)row.addProperty("survivor",now.name());
        else if(accepted>0 || source.gain(remains)>0)journal.gap("MERGE_READBACK",row);
        status(work,now.site(),row);
    }
    public void lost(ItemEntity entity,String kind,String cause) {
        if(!inside(entity) || entity.isRemoved() || entity.getItem().isEmpty())return;
        var source=entity(entity);
        consume(work("entity"),source,source.n(),obj("kind",kind,"cause",cause,"remaining",0));
    }
    private List<Held> inventory(Player player) {
        String id="player:"+player.getUUID();
        var held=new ArrayList<Held>();
        for(int i=0;i<player.getInventory().getContainerSize();i++)
            held.add(stack(site(player),id+"#"+i,id,player.getInventory().getItem(i)));
        return held;
    }
    public void playerPickup(ItemEntity item,Player player,boolean begin) {
        if(begin) {
            if(inside(item))pickups.push(new PlayerPickup(entity(item),inventory(player)));
            return;
        }
        if(pickups.isEmpty() || !pickups.peek().source.name().equals(loose(item)))return;
        var pickup=pickups.pop();
        var after=inventory(player);
        var remains=entity(item);
        var gains=new ArrayList<Delivery>();
        for(int i=0;i<after.size();i++)if(after.get(i).gain(pickup.before.get(i))>0)
            gains.add(new Delivery(pickup.before.get(i),after.get(i)));
        var work=work("player");
        int n=deliver(work,pickup.source,remains,gains,"pickup",true);
        var row=obj("kind","pickup","from",pickup.source.name(),"to","player:"+player.getUUID(),
                "requested",pickup.source.n(),"remaining",remains.n(),"accepted",n,"result",n>0?"ACCEPTED":"NOT_ACCEPTED");
        if(n!=pickup.source.gain(remains))journal.gap("PLAYER_PICKUP_READBACK",row);
        status(work,pickup.source.site(),row);
    }
    int deliver(Work work,Held original,Held remains,List<Delivery> gains,String role,boolean external) {
        int accepted=gains.stream().mapToInt(Delivery::accepted).sum();
        if(accepted<=0 || original==null || remains==null || original.gain(remains)!=accepted ||
                gains.stream().anyMatch(g->!Objects.equals(g.result.goods(),original.goods())))return 0;
        Held source=original;
        for(var gain:gains) {
            var reduced=source.count(source.n()-gain.accepted());
            if(!transfer(work,source,reduced,gain.prior,gain.result,obj("kind","move","role",role,
                    "external",external,"accepted",gain.accepted(),"remaining",reduced.n())))return original.n()-source.n();
            source=reduced;
        }
        return accepted;
    }

    private JsonObject block(Site site,BlockPos target) {
        var chunk=site.level().getChunkSource().getChunkNow(target.getX()>>4,target.getZ()>>4);
        if(chunk==null)return obj("loaded",false);
        var state=chunk.getBlockState(target);
        var fluid=state.getFluidState();
        return obj("loaded",true,"block",BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(),
                "state",state.toString(),"fluid",BuiltInRegistries.FLUID.getKey(fluid.getType()).toString(),
                "amount",fluid.getAmount(),"source",fluid.isSource());
    }
    public void dispense(ServerLevel level,BlockState state,BlockPos p,boolean begin) {
        Site site=new Site(level,p);
        if(!names.containsKey(site))return;
        if(begin) {
            if(!(site.resident() instanceof DispenserBlockEntity dispenser))return;
            var frame=new Machine(work("dispenser"),site,dispenser,List.of());
            frame.target=p.relative(state.getValue(DispenserBlock.FACING));
            frame.targetBefore=block(site,frame.target);
            machines.push(frame);
            return;
        }
        if(machines.isEmpty() || !machines.peek().site.equals(site))return;
        var frame=machines.pop();
        var row=obj("kind","dispense","machine",BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(),
                "from",name(site),"selected",frame.selected,"targetWorld",NativeBlocks.pos(frame.target),
                "targetBefore",frame.targetBefore,"targetAfter",block(site,frame.target),"attempts",frame.attempts,
                "requested",1,"accepted",0,"result","NO_ITEM");
        if(frame.selected>=0) {
            var after=slots(frame.box);
            Held source=frame.before.get(frame.selected),remains=after.get(frame.selected);
            row.addProperty("from",source.name());
            row.add("sourceBefore",source.image());
            row.add("sourceAfter",remains.image());
            row.addProperty("remaining",source.same(remains)?remains.n():0);
            row.addProperty("result",frame.success!=null?frame.success:frame.attempts.isEmpty()?"UNOBSERVED_BEHAVIOR":"REJECTED");
            boolean bucket="emptyBucket".equals(frame.success) || "fillBucket".equals(frame.success);
            if(bucket)for(int i=0;i<after.size();i++) {
                var delivery=new Delivery(frame.before.get(i),after.get(i));
                if(delivery.accepted()>0)frame.outputs.add(delivery);
            }
            boolean settled=false;
            if(frame.success!=null && source.gain(remains)==1 && frame.outputs.size()==1) {
                var output=frame.outputs.getFirst();
                var event=obj("kind",bucket?"convert":"move","machine",row.get("machine"),"role",frame.success);
                if(bucket)event.addProperty("mapping","inherit");
                if(output.accepted()==1 && transfer(frame.work,source,remains,output.prior,output.result,event)) {
                    row.addProperty("accepted",1);
                    row.addProperty("to",output.result.name());
                    row.addProperty("delivery",output.result.name().startsWith("entity:") && !output.result.name().contains("#")
                            ?"EJECTED":bucket?"RELOADED":"INSERTED");
                    row.add("output",output.result.image());
                    settled=true;
                }
            }
            if(!settled && (frame.success!=null || source.gain(remains)>0 || !frame.outputs.isEmpty()))
                journal.gap("DISPENSE_READBACK",row);
        }
        status(frame.work,site,row);
    }
    public void selected(DispenserBlockEntity block,int slot) {
        if(!machines.isEmpty() && machines.peek().box==block) {
            // getRandomSlot has now resolved any unopened loot using the vanilla path.
            machines.peek().before=slots(block);
            machines.peek().selected=slot;
        }
    }
    public void behavior(BlockSource source,String kind,DispenseBehavior.DispenseResult result) {
        if(machines.isEmpty() || machines.peek().box!=source.blockEntity())return;
        var frame=machines.peek();
        boolean success=result instanceof DispenseBehavior.DispenseResult.Success;
        frame.attempts.add(obj("kind",kind,"result",success?"SUCCESS":"REJECTED",
                "stopped",result.shouldStop(),"targetAfter",block(frame.site,frame.target)));
        if(success)frame.success=kind;
    }
    public void ejecting(BlockSource source,boolean started) {
        if(!machines.isEmpty() && machines.peek().box==source.blockEntity())machines.peek().ejecting=started;
    }
    void spawned(ItemEntity e) {
        if(machines.isEmpty())return;
        var frame=machines.peek();
        if(!frame.ejecting || e.level()!=frame.site.level())return;
        var result=entity(e);
        frame.outputs.add(new Delivery(result.count(0),result));
    }
    boolean inserting() { return !machines.isEmpty() && machines.peek().box instanceof DispenserBlockEntity; }
    void inserted(Delivery gain) { if(inserting())machines.peek().outputs.add(gain); }

    public void furnace(ServerLevel level,BlockPos pos,Container box,String role,boolean begin) {
        Site site=new Site(level,pos);
        if(!names.containsKey(site))return;
        boolean fuel=role.equals("fuel");
        if(begin) {
            var frame=new Machine(work("furnace"),site,box,slots(box));
            frame.ejecting=fuel;
            machines.push(frame);
            return;
        }
        if(machines.isEmpty() || machines.peek().box!=box)return;
        var frame=machines.pop();
        var after=slots(box);
        var source=frame.before.get(fuel?1:0);
        var remaining=after.get(fuel?1:0);
        var product=new Delivery(frame.before.get(fuel?1:2),after.get(fuel?1:2));
        String machine=BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()).toString();
        if(product.accepted()>0)frame.outputs.add(product);
        var row=obj("kind","furnace","machine",machine,"role",role,"from",source.name(),"requested",1,
                "sourceBefore",source.image(),"sourceAfter",remaining.image(),
                "remaining",source.same(remaining)?remaining.n():0);
        boolean settled=false;
        if(source.gain(remaining)==1) {
            if(fuel && frame.outputs.isEmpty()) {
                consume(frame.work,source,1,obj("kind","consume","machine",machine,"role",role));
                settled=true;
            } else if(frame.outputs.size()==1) {
                var out=frame.outputs.getFirst();
                settled=transfer(frame.work,source,remaining,out.prior,out.result,
                        obj("kind","convert","machine",machine,"role",role,"mapping","inherit"));
                row.addProperty("to",out.result.name());
                row.add("output",out.result.image());
            }
        }
        if(!fuel && !frame.before.get(1).same(after.get(1))) {
            var before=frame.before.get(1);
            var next=after.get(1);
            if(before.n()==1 && next.n()==1 && transfer(frame.work,before,next,before,next,
                    obj("kind","convert","machine",machine,"role","byproduct","mapping","inherit"))) {
                row.add("byproductBefore",before.image());
                row.add("byproductAfter",next.image());
            } else journal.gap("BYPRODUCT_READBACK",obj("before",before.image(),"after",next.image()));
        }
        row.addProperty("accepted",settled?1:0);
        row.addProperty("result",settled?"APPLIED":"UNRESOLVED");
        if(!settled)journal.gap("FURNACE_READBACK",row);
        status(frame.work,site,row);
    }
}
