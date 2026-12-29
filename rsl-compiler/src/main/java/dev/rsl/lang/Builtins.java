package dev.rsl.lang;

import dev.rsl.core.Aggregates;

import java.util.List;

import static dev.rsl.lang.Values.*;

final class Builtins {
    private Builtins() {}

    static Object call(String name, List<Object> args) {
        if (name.startsWith("math.")) name = name.substring(5);
        if (name.startsWith("tryAs<") && name.endsWith(">")) {
            require(name,args,1);
            String target = name.substring(6,name.length()-1);
            String type = "Result<"+target+",String>";
            try {
                return new Variant("Ok",List.of(cast(args.getFirst(),target)),type);
            } catch (IllegalArgumentException e) {
                return new Variant("Err",List.of(e.getMessage()),type);
            }
        }
        if (name.equals("None") || name.equals("Some") || name.equals("Ok") || name.equals("Err")) {
            require(name,args,name.equals("None") ? 0 : 1);
            return new Variant(name,args);
        }
        return Aggregates.builtin(name,args);
    }

    private static void require(String name, List<Object> args, int count) {
        if (count != args.size()) throw invalid(name + " expects " + count + " arguments",args);
    }
}
