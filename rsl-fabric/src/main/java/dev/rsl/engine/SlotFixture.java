package dev.rsl.engine;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.core.Scenario;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** A one-item laboratory request. It directly invokes container and inventory operations. */
final class SlotFixture {
    private final List<ItemStack> held=new ArrayList<>();

    private List<JsonObject> inventory(ServerLevel level,ServerPlayer player) {
        if(player!=null)return InitialContents.inventory(level,player.getInventory());
        var items=new ArrayList<JsonObject>();
        for(int i=0;i<held.size();i++) {
            var entry=InitialContents.readStack(level,held.get(i));
            entry.addProperty("slot",i);
            items.add(entry);
        }
        return items;
    }

    JsonObject transfer(ServerPlayer player,ServerLevel level,BlockPos pos,Scenario.Action action,
                        int sequence,int order) throws IOException {
        if(!level.isLoaded(pos) || !(level.getBlockEntity(pos) instanceof Container holder))
            throw new IOException("takeSlot requires a loaded container at "+pos);
        int slot=action.data().get("slot").getAsInt();
        if(slot<0 || slot>=holder.getContainerSize())throw new IOException("takeSlot outside holder "+pos+" #"+slot);
        var row=Json.obj("gt",action.gt(),"nativeTime",level.getGameTime(),"actionSeq",order,"requestSeq",sequence,
                "request",action.data(),"dimension",level.dimension().identifier().toString(),
                "name",action.port(),"recipient",player==null?"fixture":"player","accepted",true,
                "before",InitialContents.inventory(level,holder),"recipientBefore",inventory(level,player));
        if(player!=null)row.addProperty("uuid",player.getStringUUID());
        String outcome;
        if(player!=null && (player.level()!=level || player.isSpectator() || !player.isWithinBlockInteractionRange(pos,0)
                || !player.mayInteract(level,pos) || !holder.stillValid(player)))outcome="UNREACHABLE";
        else if(holder.getItem(slot).isEmpty())outcome="EMPTY";
        // Creative inventory.add may delete the overflow. The fixture transfers a real unit.
        else if(player!=null && player.getInventory().getFreeSlot()<0
                && player.getInventory().getSlotWithRemainingSpace(holder.getItem(slot))<0)outcome="FULL";
        else {
            var previous=holder.getItem(slot).copy();
            var removed=holder.removeItem(slot,1);
            if(removed.getCount()!=1)throw new IOException("Container rejected takeSlot at "+pos);
            var item=InitialContents.readStack(level,removed);
            if(player!=null && !player.getInventory().add(removed)) {
                holder.setItem(slot,previous);
                outcome="FULL";
            } else {
                if(player==null)held.add(removed);
                row.add("item",item);
                outcome="TRANSFERRED";
            }
            holder.setChanged();
        }
        row.addProperty("outcome",outcome);
        row.add("after",Json.GSON.toJsonTree(InitialContents.inventory(level,holder)));
        row.add("recipientAfter",Json.GSON.toJsonTree(inventory(level,player)));
        return row;
    }
}
