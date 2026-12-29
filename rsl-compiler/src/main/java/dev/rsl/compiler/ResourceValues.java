package dev.rsl.compiler;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.lang.Ast;
import dev.rsl.lang.Eval;
import dev.rsl.profile.TargetProfile;
import dev.rsl.space.SpatialRules;
import java.util.*;

import static dev.rsl.compiler.Sources.error;

/** Physical values cross ordinary parameters and immutable records. Resolve each
 * resource against the target catalog, even when no cell consumes the value. */
final class ResourceValues {
    private ResourceValues() {}

    static String name(Eval.Struct value) {return String.valueOf(value.fields().get("id"));}

    static Map<String,String> state(Eval.Struct value) {
        var result=new LinkedHashMap<String,String>();
        if(value.fields().get("state") instanceof Map<?,?> values)
            values.forEach((k,v)->result.put(k.toString(),String.valueOf(v)));
        return result;
    }

    static JsonObject data(Eval.Struct value) {
        return Json.GSON.toJsonTree(value.fields().get("nbt")).getAsJsonObject();
    }

    static void check(TargetProfile profile,String declared,Object value,Ast.Node where) {
        String kind=declared==null?"":declared.trim().replaceFirst("^readonly\\s+","");
        String id=value instanceof String key?key:null;
        Map<String,String> props=Map.of();
        Eval.Struct typed=value instanceof Eval.Struct item?item:null;
        if(typed!=null) {
            kind=typed.type();
            id=name(typed);
            props=state(typed);
        }
        if(id==null)return;
        try {
            switch(kind) {
                case "Block" -> profile.blockInfo(id);
                case "BlockState","BlockEntity" -> {
                    profile.block(id,props);
                    if(kind.equals("BlockEntity")) {
                        if(!profile.blockInfo(id).blockEntity())throw new IllegalArgumentException(id+" 不是方块实体");
                        for(var key:data(typed).keySet())
                            if(Set.of("id","x","y","z","UUID","Items","items","inventory").contains(key))
                                throw new IllegalArgumentException(key+" 由持有者、坐标及 inventory 维护");
                    }
                }
                case "Fluid" -> {
                    if(!profile.registry("minecraft:fluid").contains(id))throw new IllegalArgumentException("未知流体 "+id);
                    if(!props.isEmpty())profile.block(id,props);
                }
                case "Item" -> profile.itemInfo(id);
                case "ItemStack" -> {
                    var stack=Json.GSON.toJsonTree(typed.fields()).getAsJsonObject();
                    SpatialRules.validateInventory(profile,id,stack.get("count").getAsInt(),stack.getAsJsonObject("components"));
                }
                case "Dimension" -> profile.dimension(switch(id) {
                    case "minecraft:nether" -> "minecraft:the_nether";
                    case "minecraft:end" -> "minecraft:the_end";
                    default -> id;
                });
                case "Biome" -> {
                    if(!profile.registry("minecraft:worldgen/biome").contains(id))throw new IllegalArgumentException("未知生物群系 "+id);
                }
                case "Entity" -> {
                    if(!profile.entities().contains(id))throw new IllegalArgumentException("未知实体 "+id);
                }
            }
        } catch(IllegalArgumentException ex) {
            throw error(where,kind.equals("ItemStack")?"INVENTORY_RANGE":"RESOURCE",kind+" "+ex.getMessage());
        }
    }
}
