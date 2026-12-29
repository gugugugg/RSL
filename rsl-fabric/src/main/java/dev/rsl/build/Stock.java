package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.build.BuildPlan.Step;
import dev.rsl.core.Json;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import java.util.*;
import static dev.rsl.build.BuildSession.require;

/** One withdrawal may span a player's inventory and several authorized supply slots. */
final class Stock {
    private record Share(Container source,int slot,int amount) {}
    private final WorldSite site;
    private final List<Share> sources;
    private final Inventory bag;
    private final int hand;

    private final boolean returnBucket;
    private Map<Integer,ItemStack> receipt=Map.of();

    private Stock(WorldSite site,List<Share> sources,int hand,boolean returnBucket) {
        this.returnBucket=returnBucket;
        this.site=site;
        this.sources=List.copyOf(sources);
        this.bag=site.player.getInventory();
        this.hand=hand;
    }
    static List<JsonObject> rows(JsonObject snapshot) {
        return snapshot.has("sources")?snapshot.getAsJsonArray("sources").asList().stream().map(JsonElement::getAsJsonObject).toList()
                : snapshot.has("slot")?List.of(snapshot):List.of();
    }
    static Stock find(WorldSite site, Step s, int needed) {
        ItemStack target=site.desired(s);
        require(!target.isEmpty(),"UNOBTAINABLE",s.block()+" has no survival placement item");
        var bag=site.player.getInventory();
        var shares=new ArrayList<Share>();
        var plan=site.session.plan;
        var earmarked=plan.reserved.get(BuildOccupancy.group(s));
        if (earmarked!=null) {
            var fixed=restore(site,s,earmarked);
            int total=0;
            for (var share:fixed.sources) {
                var stack=share.source.getItem(share.slot);
                require(ItemStack.isSameItemSameComponents(stack,target)
                        && share.source.canTakeItem(bag,share.slot,stack)
                        && site.session.occupancy.available(s,share.source!=bag,share.slot,stack.getCount())>=share.amount,
                        "STOCK_CHANGED","Release and reclaim the changed supply at "+s.location());
                total+=share.amount;
            }
            require(total==needed,"STOCK_CHANGED","Recheck the claimed amount at "+s.location());
            return new Stock(site,fixed.sources,bag.getSelectedSlot(),s.fluid());
        }
        int rest=gather(shares,site,s,bag,36,target,needed);
        if (rest>0 && plan.supply!=null && site.session.allowed("stock",s.part())) {
            Container supply=site.supply(plan.supply);
            rest=gather(shares,site,s,supply,supply.getContainerSize(),target,rest);
        }
        require(rest==0,"MISSING_MATERIAL","Add "+rest+" × "+s.item()+" to backpack or authorized supply");
        return new Stock(site,shares,bag.getSelectedSlot(),s.fluid());
    }
    private static int gather(List<Share> shares, WorldSite site, Step s, Container source, int size, ItemStack desired,int rest) {
        var bag=site.player.getInventory();
        for (int i=0;i<size && rest>0;i++) {
            var stack=source.getItem(i);
            if (!ItemStack.isSameItemSameComponents(stack,desired) || !source.canTakeItem(bag,i,stack)) continue;
            int take=Math.min(rest,site.session.occupancy.available(s,source!=bag,i,stack.getCount()));
            if (take>0) { shares.add(new Share(source,i,take)); rest-=take; }
        }
        return rest;
    }
    static Stock restore(WorldSite site,Step s,JsonObject before) {
        var all=new ArrayList<Share>();
        for (var row:rows(before)) {
            boolean shared=row.get("supply").getAsBoolean();
            require(!shared || site.session.allowed("stock",s.part()),"FORBIDDEN","Supply grant required");
            var source=shared?site.supply(site.session.plan.supply):site.player.getInventory();
            all.add(new Share(source,row.get("slot").getAsInt(),row.has("take")?row.get("take").getAsInt():s.cost()));
        }
        return new Stock(site,all,before.get("hand").getAsInt(),s.fluid());
    }
    static JsonObject reread(WorldSite site, Step s, JsonObject before) {
        if (!before.has("slot")) return new JsonObject();
        var snapshot=restore(site,s,before).snapshot(0);
        if (!before.has("take")) snapshot.remove("take");
        return snapshot;
    }
    JsonObject snapshot(int spend) {
        JsonArray parts=new JsonArray();
        var held=bag.getItem(hand).copy();
        for (var part:sources) {
            var stack=part.source.getItem(part.slot).copy();
            if (spend<0 && receipt.containsKey(part.slot)) stack=receipt.get(part.slot).copy();
            int n=Math.min(part.amount,spend);
            if (n>0) {
                boolean bucket=returnBucket && (stack.is(Items.WATER_BUCKET) || stack.is(Items.LAVA_BUCKET));
                stack.shrink(n);
                if (bucket && stack.isEmpty()) stack=new ItemStack(Items.BUCKET);
                spend-=n;
            }
            if (part.source==bag && part.slot==hand) held=stack.copy();
            parts.add(Json.obj("slot",part.slot,"supply",part.source!=bag,"take",part.amount,"stack",site.stack(stack)));
        }
        JsonObject result=parts.get(0).getAsJsonObject().deepCopy();
        if (parts.size()>1) result.add("sources",parts);
        result.addProperty("hand",hand);
        result.add("held",site.stack(held));
        return result;
    }
    static Stock held(WorldSite site) {
        var bag=site.player.getInventory();
        return new Stock(site,List.of(new Share(bag,bag.getSelectedSlot(),1)),bag.getSelectedSlot(),false);
    }
    /** Predict the inventory side before a real withdrawal from a holder or bucket interaction. */
    static Stock incoming(WorldSite site, ItemStack incoming,boolean bucket) {
        var bag=site.player.getInventory();
        int hand=bag.getSelectedSlot();
        var finalStacks=new LinkedHashMap<Integer,ItemStack>();
        int left=incoming.getCount();
        if (bucket) {
            var original=bag.getItem(hand);
            require(original.is(Items.BUCKET),"NEED_BUCKET","Hold an empty bucket to recover the source");
            if (original.getCount()==1) {
                finalStacks.put(hand,incoming.copy());
                left=0;
            } else finalStacks.put(hand,original.copyWithCount(original.getCount()-1));
        }
        for(int pass=0;pass<2 && left>0;pass++) for(int i=0;i<36 && left>0;i++) {
            if (finalStacks.containsKey(i)) continue;
            var old=bag.getItem(i);
            if (pass==0 ? !ItemStack.isSameItemSameComponents(old,incoming) : !old.isEmpty()) continue;
            int n=Math.min(left,bag.getMaxStackSize(incoming)-old.getCount());
            if (n<=0)continue;
            finalStacks.put(i,incoming.copyWithCount(n+old.getCount()));
            left-=n;
        }
        require(left==0,"NEEDS_SPACE","Free backpack space to receive "+incoming);
        var result=new Stock(site,finalStacks.keySet().stream().map(i->new Share(bag,i,0)).toList(),hand,false);
        result.receipt=finalStacks;
        return result;
    }

    void withdraw(Container holder,int slot,ItemStack received) {
        var removed=holder.removeItem(slot,received.getCount());
        require(ItemStack.matches(removed,received),"RECONCILE","Container changed during withdrawal");
        receipt.forEach((i,stack)->bag.setItem(i,stack.copy()));
        holder.setChanged();
        bag.setChanged();
        site.player.inventoryMenu.broadcastChanges();
    }
    void transfer(Container target,int dest,int count) {
        int remaining=count;
        for (var p:sources) {
            int n=Math.min(p.amount,remaining);
            require(p.source!=target && p.source.canTakeItem(bag,p.slot,p.source.getItem(p.slot)),"FORBIDDEN","Stock source inaccessible");
            var moved=p.source.removeItem(p.slot,n);
            if (target.getItem(dest).isEmpty()) target.setItem(dest,moved);
            else target.getItem(dest).grow(moved.getCount());
            remaining-=moved.getCount();
            p.source.setChanged();
        }
        target.setChanged();
        site.player.inventoryMenu.broadcastChanges();
        require(remaining==0,"RECONCILE","Incomplete transfer");
    }
    void debit() {
        for (var p:sources) {
            var actual=p.source.getItem(p.slot);
            require(actual.getCount()>=p.amount && p.source.canTakeItem(bag,p.slot,actual),"RECONCILE","Stock changed");
        }
        for (var p:sources) {
            var moved=p.source.removeItem(p.slot,p.amount);
            if (returnBucket && (moved.is(Items.WATER_BUCKET)||moved.is(Items.LAVA_BUCKET)))
                p.source.setItem(p.slot,new ItemStack(Items.BUCKET));
            p.source.setChanged();
        }
        site.player.inventoryMenu.broadcastChanges();
    }
    void inHand(Runnable use) {
        // Reserve only the requested shares. Preserve the selected stack, including unrelated material.
        var staged=sources.getFirst().source.getItem(sources.getFirst().slot).copyWithCount(0);
        int total=0;
        for (var p:sources) {
            var moved=p.source.removeItem(p.slot,p.amount);
            if (total==0) staged=moved.copy(); else staged.grow(moved.getCount());
            total+=moved.getCount();
        }
        var previous=bag.getItem(hand);
        bag.setItem(hand,staged);
        try {
            use.run();
        } finally {
            var remainder=bag.getItem(hand);
            bag.setItem(hand,previous);
            for (var p:sources.reversed()) {
                int n=Math.min(p.amount,remainder.getCount());
                if (n>0) {
                    var old=p.source.getItem(p.slot);
                    if (old.isEmpty()) p.source.setItem(p.slot,remainder.copyWithCount(n));
                    else if (ItemStack.isSameItemSameComponents(old,remainder)) old.grow(n);
                    else site.player.getInventory().placeItemBackInInventory(remainder.copyWithCount(n),net.minecraft.util.Prediction.SERVER_ONLY);
                    remainder.shrink(n);
                }
                p.source.setChanged();
            }
            bag.setChanged();
            site.player.inventoryMenu.broadcastChanges();
        }
    }
}
