package dev.rsl.compiler;

import com.google.gson.JsonObject;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.SyntaxError;
import java.util.*;
import java.util.function.Function;
import static dev.rsl.core.Json.obj;

/** Freeze provenance and space separately. No world object or script closure enters a test contract. */
final class LogisticsCompiler {
    private LogisticsCompiler() {}

    static JsonObject compile(Call c, Function<Expr,JsonObject> expression,
                              Function<Expr,JsonObject> region, Function<Expr,String> text) {
        if (!(c.callee() instanceof Name fn)) return null;
        String name=fn.name();
        var keys=switch(name) {
            case "entered","killedIn" -> List.of("source","region","by");
            case "deathDrops" -> List.of("source","item");
            case "deliveredOnce" -> List.of("source","region");
            case "naturalSpawns" -> List.of("entity","region","by");
            case "newDeliveries" -> List.of("region","item","source");
            case "rate" -> List.of("source");
            default -> null;
        };
        if (keys==null) return null;
        var frozen=obj("op","logistics","name",name);
        int next=0;
        for (var arg:c.args()) {
            String key=arg.name();
            if (key==null) {
                while (next<keys.size() && frozen.has(keys.get(next))) next++;
                if (next<keys.size()) key=keys.get(next++);
            }
            if (key==null || !keys.contains(key) || frozen.has(key))
                throw new SyntaxError(arg.span(),"LOGISTICS_ARGUMENT "+name+" 的参数多余或重复 "+key);
            var value=arg.value();
            switch(key) {
                case "source" -> frozen.add(key,expression.apply(value));
                case "region" -> frozen.add(key,region.apply(value));
                case "by" -> {
                    String by=value instanceof Name n?n.name():text.apply(value);
                    if (!Set.of("point","overlap","contained").contains(by))
                        throw new SyntaxError(value.span(),"LOGISTICS_REGION 未知空间判据 "+by);
                    frozen.addProperty(key,by);
                }
                default -> frozen.addProperty(key,text.apply(value));
            }
        }
        for(String key:keys) if(!frozen.has(key)) {
            if(key.equals("by")) frozen.addProperty(key,"point");
            else if(!name.equals("newDeliveries") || !key.equals("source"))
                throw new SyntaxError(c.span(),"LOGISTICS_ARGUMENT "+name+" 缺少参数 "+key);
        }
        return frozen;
    }
}
