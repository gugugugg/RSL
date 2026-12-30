package dev.rsl.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.*;

/** Chunk identities derived from the frozen observation region, independently of the engine log. */
public record SpawnTarget(String dimension, int x, int z) {
    public static Set<SpawnTarget> requested(Installation installation, JsonElement expression) {
        var targets=new LinkedHashSet<SpawnTarget>();
        collect(installation,expression,targets);
        return targets;
    }

    private static void collect(Installation installation,JsonElement node,Set<SpawnTarget> targets) {
        if(node==null)return;
        if(node.isJsonArray())for(var child:node.getAsJsonArray())collect(installation,child,targets);
        if(!node.isJsonObject())return;
        var expression=node.getAsJsonObject();
        if(expression.has("name") && expression.get("name").isJsonPrimitive() &&
                "naturalSpawns".equals(expression.get("name").getAsString()) && expression.has("region")) {
            var region=expression.getAsJsonObject("region");
            String part=region.get("part").getAsString();
            if(region.has("positions"))for(var pos:region.getAsJsonArray("positions")) {
                var world=installation.world(part,Json.GSON.fromJson(pos,Pos.class));
                targets.add(new SpawnTarget(installation.dimension(part),world.x()>>4,world.z()>>4));
            }
            return;
        }
        for(var field:expression.entrySet())collect(installation,field.getValue(),targets);
    }

    public static Set<SpawnTarget> trial(Installation installation,Scenario.Trial trial) {
        var targets=new LinkedHashSet<SpawnTarget>();
        for(var action:trial.actions())collect(installation,action.data(),targets);
        for(var check:trial.checks())collect(installation,check.expression(),targets);
        return targets;
    }

    public static Set<SpawnTarget> site(Installation installation) {
        var targets=new LinkedHashSet<SpawnTarget>();
        for(var part:installation.parts().values()) {
            if(part.min()==null || part.max()==null)continue;
            for(int x=part.min().x()>>4;x<=part.max().x()>>4;x++)
                for(int z=part.min().z()>>4;z<=part.max().z()>>4;z++)
                    targets.add(new SpawnTarget(part.dimension(),x,z));
        }
        return targets;
    }
}
