package dev.rsl.sim;

import com.google.gson.JsonObject;
import java.util.*;

/** The archive reader shares identical pin maps. Convert each run to one
 * immutable level map while keeping every boundary in its own timeline. */
final class SampleLevels {
    private JsonObject last;
    private Map<String,Integer> levels=Map.of();

    Map<String,Integer> read(JsonObject row,boolean skipNulls) {
        var pins=row.getAsJsonObject("values");
        if(pins!=last) {
            var fresh=new LinkedHashMap<String,Integer>();
            if(pins!=null)for(var entry:pins.entrySet())
                if(!skipNulls || !entry.getValue().isJsonNull())
                    fresh.put(entry.getKey(),entry.getValue().getAsInt());
            if(!fresh.equals(levels))levels=Map.copyOf(fresh);
            last=pins;
        }
        return levels;
    }
}
