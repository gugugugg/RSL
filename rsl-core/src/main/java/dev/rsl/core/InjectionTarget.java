package dev.rsl.core;

import com.google.gson.JsonObject;
import dev.rsl.space.Region;
import dev.rsl.core.Scenario.Action;

import java.util.*;

/** Re-evaluate a frozen public-region ordinal or named entity on the selected candidate. */
public final class InjectionTarget {
    private InjectionTarget() {}
    public static Pos point(Region region,int ordinal) {
        if(ordinal<0 || ordinal>=region.size())throw new IllegalArgumentException("INJECTION_POINT "+ordinal+" / "+region.size());
        var it=region.iterator();
        for(int i=0;i<ordinal;i++)it.next();
        return it.next();
    }
    public static Pos entityCell(JsonObject entity) {
        var p=entity.getAsJsonObject("pos");
        return new Pos((int)Math.floor(p.get("x").getAsDouble()),(int)Math.floor(p.get("y").getAsDouble()),
                (int)Math.floor(p.get("z").getAsDouble()));
    }
    public static Action resolve(Blueprint bp,Action action) {
        if(!action.kind().equals("inject") || !action.data().has("selection"))return action;
        var data=action.data().deepCopy();
        var rule=data.getAsJsonObject("selection");
        String part=data.get("part").getAsString();
        Pos point;
        if(rule.has("entityName")) {
            String name=rule.get("entityName").getAsString();
            var matching=bp.entities().stream().filter(e->e.has("name") && name.equals(e.get("name").getAsString())
                    && part.equals(e.get("part").getAsString()) && Objects.equals(data.get("holderId"),e.get("id"))).toList();
            if(matching.size()!=1)throw new IllegalArgumentException("FIXED_HOLDER "+part+"."+name);
            point=entityCell(matching.getFirst());
        } else {
            String name=rule.get("area").getAsString();
            var areas=bp.metadata().getAsJsonObject("publicAreas");
            var area=areas==null?null:areas.getAsJsonObject(name);
            if(area==null || !Objects.equals(data.get("part"),area.get("part"))
                    || !Objects.equals(rule.get("owner"),area.get("owner"))
                    || !Objects.equals(rule.get("readonly"),area.get("readonly")))
                throw new IllegalArgumentException("FIXED_AREA "+name);
            point=point(Json.GSON.fromJson(area.get("region"),Region.class),rule.get("ordinal").getAsInt());
            if(data.has("holderId") && bp.cell(part,point)
                    .filter(cell->cell.block().equals(data.get("holderId").getAsString())).isEmpty())
                throw new IllegalArgumentException("FIXED_HOLDER "+name+" "+point);
        }
        data.add("pos",Json.GSON.toJsonTree(point));
        return new Action(action.gt(),action.kind(),action.port(),data,action.source());
    }
}
