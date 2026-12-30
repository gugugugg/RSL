package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.sim.TimingTrace.text;

/** Preserve expression order. Neither side is a target when both depend on the run. */
final class ComparisonFacts {
    private ComparisonFacts() {}

    static String type(Object x) {
        String numeric=Numbers.typeOf(x);
        if(numeric!=null)return numeric;
        return switch(x) {
            case Boolean b -> "Bool";
            case String s -> "String";
            case ValueProgram.Fields fields -> fields.type();
            case ValueProgram.Choice choice -> choice.type();
            case Aggregates.Tagged t -> switch(t.tag()) {
                case "Ok","Err" -> "Result";
                case "Some","None" -> "Optional";
                default -> t.tag();
            };
            case Aggregates.Typed aggregate -> aggregate.type();
            case List<?> l -> "List";
            case Set<?> s -> "Set";
            case Map<?,?> m -> "Map";
            case null -> "UNKNOWN";
            default -> x.getClass().getSimpleName();
        };
    }
    static JsonElement value(Object x) {
        if(x instanceof Numbers.Quantity q) {
            if(q.denominator().equals(BigInteger.ONE))return new JsonPrimitive(q.numerator());
            return obj("numerator",q.numerator(),"denominator",q.denominator());
        }
        if(x instanceof Aggregates.RangeValue r)return Aggregates.encode(r);
        return Json.GSON.toJsonTree(x);
    }
    private static Object edgeTime(Object operand) {
        if(operand instanceof Aggregates.Tagged outer && outer.tag().equals("Ok") && !outer.items().isEmpty()
                && outer.items().getFirst() instanceof Aggregates.Tagged inner && inner.tag().equals("Some")
                && !inner.items().isEmpty() && inner.items().getFirst() instanceof ValueProgram.Fields fields
                && fields.type().equals("Edge"))return fields.fields().get("time");
        return null;
    }
    private static String unit(Object x,JsonObject expression) {
        if(x instanceof Numbers.Quantity q)return switch(q.dimension().type()) {
            case "Duration" -> "gt";
            case "WallDuration" -> "wall.s";
            case "ItemCount" -> "item";
            case "Length" -> "block";
            case "Angle" -> "degree";
            default -> q.dimension().type();
        };
        if(!(x instanceof Number))return null;
        return switch(text(expression,"op")) {
            case "quantity" -> "item";
            case "entityCount" -> "entity";
            case "value" -> "power";
            default -> "1";
        };
    }
    private static JsonElement difference(Object actual,Object target) {
        if(actual instanceof Number a && target instanceof Number b)
            return new JsonPrimitive(new BigDecimal(a.toString()).subtract(new BigDecimal(b.toString())));
        if(actual instanceof Numbers.Quantity a && target instanceof Numbers.Quantity b && a.dimension().equals(b.dimension())) {
            var delta=a.numerator().multiply(b.denominator()).subtract(b.numerator().multiply(a.denominator()));
            return value(new Numbers.Quantity(delta,a.denominator().multiply(b.denominator()),a.dimension()));
        }
        return null;
    }
    private static boolean dependsOnLocal(JsonElement expr) {
        if(expr==null)return false;
        if(expr.isJsonObject()) {
            var node=expr.getAsJsonObject();
            if("local".equals(text(node,"op")))return true;
            for(var e:node.entrySet())if(dependsOnLocal(e.getValue()))return true;
        } else if(expr.isJsonArray())for(var item:expr.getAsJsonArray())if(dependsOnLocal(item))return true;
        return false;
    }
    static JsonObject describe(ReadTrace.Comparison c) {
        Object left=c.left(),right=c.right();
        var l=c.expression().getAsJsonObject("left");
        var r=c.expression().getAsJsonObject("right");
        boolean readLeft=c.split()>c.from(),readRight=c.end()>c.split();
        boolean edgeLeft=left instanceof Aggregates.Tagged && Numbers.isTime(right);
        boolean edgeRight=right instanceof Aggregates.Tagged && Numbers.isTime(left);
        var result=obj("operator",text(c.expression(),"op"),"leftType",type(left),"rightType",type(right),
                "leftReads",obj("offset",c.from(),"count",c.split()-c.from()),
                "rightReads",obj("offset",c.split(),"count",c.end()-c.split()));
        if(c.result()!=null)result.add("result",value(c.result()));
        result.add("left",value(left));
        result.add("right",value(right));
        if(readLeft==readRight || dependsOnLocal(readLeft?r:l))return result;
        Object target=readLeft?right:left;
        result.addProperty("targetSide",readLeft?"right":"left");
        result.add("expected",value(target));
        Object actual=readLeft?left:right;
        if(edgeLeft || edgeRight)actual=edgeTime(actual);
        String unit=unit(actual==null?target:actual,readLeft?l:r);
        if(unit!=null)result.addProperty("unit",unit);
        if(actual!=null) {
            result.add("actual",value(actual));
            var delta=difference(actual,target);
            if(delta!=null)result.add("delta",delta);
        }
        return result;
    }
}
