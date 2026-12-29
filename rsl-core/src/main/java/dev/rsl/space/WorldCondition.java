package dev.rsl.space;

import com.google.gson.*;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.core.ValueProgram;
import java.util.*;

/** A site predicate keeps the local point and the composed machine position separately.
 * Apply the final mounting only when evaluating that site or deriving a deployment snapshot. */
public final class WorldCondition {
    private WorldCondition() {}

    public record Result(boolean matches,List<Pos> points) {
        public Result { points=List.copyOf(points); }
    }

    private static Pos at(JsonElement value,Transform pose) {
        return pose.at(Json.GSON.fromJson(value,Pos.class));
    }

    /** Convert machine coordinates to the mounted coordinate frame. A new term starts with local coordinates. */
    public static void project(JsonObject term,Transform pose) {
        var point=term.get(term.has("partitionPoint")?"partitionPoint":"localPoint");
        if(point!=null)term.add("partitionPoint",Json.GSON.toJsonTree(at(point,pose)));
        var points=term.getAsJsonArray(term.has("partitionPoints")?"partitionPoints":"localPoints");
        if(points!=null) {
            var converted=new JsonArray();
            for(var row:points)converted.add(Json.GSON.toJsonTree(at(row,pose)));
            term.add("partitionPoints",converted);
        }
    }

    public static Result check(JsonObject term,Transform mount) {
        String field=term.get("field").getAsString();
        if(field.equals("world.expression")) {
            var points=new ArrayList<Pos>();
            for(var position:term.getAsJsonArray("partitionPoints"))points.add(at(position,mount));
            var interpreter=new ValueProgram() {
                @Override protected Object observation(JsonObject node,int gt,String phase) {
                    if(!node.get("op").getAsString().equals("slot"))
                        throw new IllegalArgumentException("Unsupported world observation "+node.get("op"));
                    return points.get(node.get("slot").getAsInt());
                }
            };
            var result=interpreter.evaluate(term.getAsJsonObject("expression"),0,"site");
            if(!(result instanceof Boolean answer))throw new IllegalArgumentException("World condition must be Bool");
            return new Result(answer,points);
        }
        var point=at(term.get("partitionPoint"),mount);
        String value=switch(field) {
            case "world.x" -> Integer.toString(point.x());
            case "world.y" -> Integer.toString(point.y());
            case "world.z" -> Integer.toString(point.z());
            case "world.pos" -> point.key();
            default -> throw new IllegalArgumentException("Unknown coordinate "+field);
        };
        var allowed=term.getAsJsonArray("allowed");
        var op=term.get("op").getAsString();
        boolean equal=allowed.asList().stream().anyMatch(v->v.getAsString().equals(value));
        boolean matches=switch(op) {
            case "==" -> equal;
            case "!=" -> !equal;
            case "<" -> Long.parseLong(value)<allowed.get(0).getAsLong();
            case "<=" -> Long.parseLong(value)<=allowed.get(0).getAsLong();
            case ">" -> Long.parseLong(value)>allowed.get(0).getAsLong();
            case ">=" -> Long.parseLong(value)>=allowed.get(0).getAsLong();
            default -> throw new IllegalArgumentException("Unknown comparison "+op);
        };
        return new Result(matches,List.of(point));
    }
}
