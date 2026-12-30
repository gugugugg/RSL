package dev.rsl.space;

import com.google.gson.JsonObject;
import dev.rsl.core.Aggregates;
import dev.rsl.core.Json;
import dev.rsl.core.Numbers;
import dev.rsl.core.Pos;
import java.math.BigInteger;

/** The installed axis, contacts and reading belong to one placement, never to its specification. */
public final class PortOffset {
    private PortOffset() {}

    public static boolean isOffset(JsonObject measurement) {
        return measurement.has("kind") && "portOffset".equals(measurement.get("kind").getAsString());
    }

    public static long distance(Pos a,Pos b,Pos axis) {
        return ((long)b.x()-a.x())*axis.x()+((long)b.y()-a.y())*axis.y()+((long)b.z()-a.z())*axis.z();
    }

    public static boolean satisfies(JsonObject check,long distance) {
        var limit=Numbers.whole(Aggregates.decode(check.get("limit")));
        return Numbers.compare(check.get("comparison").getAsString(),BigInteger.valueOf(distance).compareTo(limit));
    }

    public static Long read(JsonObject measurement) {
        var a=measurement.getAsJsonObject("sourceContact");
        var b=measurement.getAsJsonObject("destinationContact");
        if(a==null || b==null || !a.has("pos") || !b.has("pos") || !measurement.has("installedAxis")
                || !a.get("part").equals(b.get("part")))return null;
        return distance(Json.GSON.fromJson(a.get("pos"),Pos.class),Json.GSON.fromJson(b.get("pos"),Pos.class),
                Pos.dir(measurement.get("installedAxis").getAsString()));
    }
}
