package dev.rsl.core;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Resolve only the observations assigned to this trial by the frozen sample roster. */
public final class FarmObservation {
    private FarmObservation() {}

    public static JsonObject plan(Scenario scenario,String trial) {
        var dependencies=scenario.dependencies();
        var slots=dependencies.getAsJsonObject("farmSlots");
        return slots!=null && slots.has(trial)?dependencies.getAsJsonObject("farmPlan"):null;
    }

    public static JsonObject entry(JsonObject plan) {
        if(plan==null || !plan.has("entryRegion"))return null;
        var region=plan.getAsJsonObject("entryRegion");
        String by=plan.has("entryBy")?plan.get("entryBy").getAsString():
                plan.has("by")?plan.get("by").getAsString():"point";
        if(!Set.of("point","contained","overlap").contains(by) || !region.has("part") ||
                region.get("part").getAsString().isBlank() || !region.has("positions") ||
                region.getAsJsonArray("positions").isEmpty())
            throw new IllegalArgumentException("FARM_ENTRY_REGION 需要指定分区、位置和空间判据");
        for(var point:region.getAsJsonArray("positions"))for(String axis:List.of("x","y","z")) {
            var coordinate=point.getAsJsonObject().get(axis);
            if(coordinate==null || !coordinate.isJsonPrimitive() || !coordinate.getAsJsonPrimitive().isNumber())
                throw new IllegalArgumentException("FARM_ENTRY_REGION 入口坐标缺少 "+axis);
            coordinate.getAsBigDecimal().intValueExact();
        }
        return obj("op","logistics","name","entered","region",region,"by",by);
    }

    public record Target(String holder,String part,Pos local,Integer slot) {}
    public static Target target(String key) {
        int slotAt=key.lastIndexOf('#');
        String holder=slotAt<0?key:key.substring(0,slotAt);
        try {
            Integer slot=slotAt<0?null:Integer.valueOf(key.substring(slotAt+1));
            if(slot!=null && (slot<0 || !key.equals(holder+"#"+slot)))return null;
            if(holder.startsWith("entity:"))return new Target(holder,null,null,slot);
            int partAt=holder.lastIndexOf('@');
            if(partAt<=0)return null;
            var coords=holder.substring(partAt+1).split(",",-1);
            if(coords.length!=3)return null;
            var pos=new Pos(Integer.parseInt(coords[0]),Integer.parseInt(coords[1]),Integer.parseInt(coords[2]));
            String part=holder.substring(0,partAt);
            return holder.equals(LogisticsWait.holder(part,pos))?new Target(holder,part,pos,slot):null;
        } catch(NumberFormatException ex) {
            return null;
        }
    }
}
