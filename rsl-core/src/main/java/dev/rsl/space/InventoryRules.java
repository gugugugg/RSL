package dev.rsl.space;

import com.google.gson.JsonObject;
import dev.rsl.profile.TargetProfile;
import java.util.*;

/** Slot semantics for the installed object. Cargo uses the same stack rules for
 * entity containers, one half of a double chest and standalone containers. */
public final class InventoryRules {
    private InventoryRules() {}

    public static int capacity(String id) {
        if(!id.startsWith("minecraft:"))return -1;
        String path=id.substring("minecraft:".length());
        return switch(path) {
            case "hopper","hopper_minecart","brewing_stand" -> 5;
            case "furnace","smoker","blast_furnace" -> 3;
            case "dropper","dispenser","crafter" -> 9;
            case "chiseled_bookshelf" -> 6;
            case "jukebox","decorated_pot","lectern" -> 1;
            case "chest","trapped_chest","barrel","chest_minecart","shulker_box" -> 27;
            default -> path.endsWith("_shulker_box") || path.endsWith("copper_chest")
                    || path.endsWith("_chest_boat") || path.endsWith("_chest_raft") ? 27 : -1;
        };
    }

    public static void validate(TargetProfile profile,String holder,int slot,JsonObject stack) {
        int capacity=capacity(holder);
        if(slot<0 || slot>=capacity)throw new IllegalArgumentException(holder+" slot "+slot+" outside 0.."+(capacity-1));
        String id=stack.get("id").getAsString();
        int count=stack.get("count").getAsInt();
        var components=stack.getAsJsonObject("components");
        SpatialRules.validateInventory(profile,id,count,components);
        boolean allowed=switch(holder) {
            case "minecraft:furnace","minecraft:smoker","minecraft:blast_furnace" ->
                    slot==0 || slot==1 && (has(profile,id,components,"minecraft:cooking_fuel") || id.equals("minecraft:bucket"));
            case "minecraft:brewing_stand" -> switch(slot) {
                case 4 -> has(profile,id,components,"minecraft:brewing_fuel");
                case 3 -> true; // Recipe ingredients are checked by the active data pack.
                default -> count==1 && profile.tag("minecraft:item","minecraft:brewing_potion_inputs").contains(id);
            };
            case "minecraft:chiseled_bookshelf" ->
                    count==1 && profile.tag("minecraft:item","minecraft:bookshelf_books").contains(id);
            case "minecraft:lectern" -> count==1 && Set.of("minecraft:written_book","minecraft:writable_book").contains(id);
            case "minecraft:jukebox" -> count==1 && has(profile,id,components,"minecraft:jukebox_playable");
            default -> !holder.endsWith("shulker_box") || !id.endsWith("shulker_box");
        };
        if(!allowed)throw new IllegalArgumentException(holder+" slot "+slot+" cannot accept "+id+" ×"+count);
    }

    private static boolean has(TargetProfile profile,String id,JsonObject components,String type) {
        return components.has(type) || profile.itemInfo(id).components().containsKey(type);
    }
}
