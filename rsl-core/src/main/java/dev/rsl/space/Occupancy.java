package dev.rsl.space;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;

/** Exact initial occupancy. Dense runs stay boxes. In a sparse lattice a
 * section mask is smaller than repeating a pair of positions for every dot. */
public final class Occupancy {
    private final SortedMap<Pos,BitSet> sections=new TreeMap<>();

    private void add(Pos p) {
        var section=new Pos(p.x()>>4,p.y()>>4,p.z()>>4);
        sections.computeIfAbsent(section,k->new BitSet(4096))
                .set((p.y()&15)<<8 | (p.z()&15)<<4 | (p.x()&15));
    }

    public static JsonElement encode(List<Pos> cells) {
        Region runs=Region.of(cells);
        if(Semantics.isV4() && runs.boxCount()>12) {
            var mask=new Occupancy();
            cells.forEach(mask::add);
            // One full mask uses 684 base64 characters, roughly twelve single-cell boxes.
            if(runs.boxCount()>12L*mask.sections.size())return Json.obj("sectionMasks",mask.rows());
        }
        return Json.GSON.toJsonTree(runs);
    }

    private JsonArray rows() {
        var result=new JsonArray();
        sections.forEach((at,bits)->result.add(Json.obj("section",at,"bits",
                Base64.getEncoder().encodeToString(bits.toByteArray()))));
        return result;
    }

    public static void project(JsonObject value,Transform transform) {
        var next=new Occupancy();
        for(var item:value.getAsJsonArray("sectionMasks")) {
            var row=item.getAsJsonObject();
            var origin=Json.GSON.fromJson(row.get("section"),Pos.class).scale(16);
            var bits=BitSet.valueOf(Base64.getDecoder().decode(row.get("bits").getAsString()));
            if(bits.length()>4096)throw new IllegalArgumentException("INVALID_SECTION_MASK "+origin.key());
            for(int i=bits.nextSetBit(0);i>=0;i=bits.nextSetBit(i+1))
                next.add(transform.at(origin.add(i&15,i>>>8,(i>>>4)&15)));
        }
        value.add("sectionMasks",next.rows());
    }
}
