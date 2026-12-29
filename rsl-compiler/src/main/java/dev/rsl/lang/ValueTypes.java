package dev.rsl.lang;

import dev.rsl.core.Aggregates;
import dev.rsl.core.Numbers;
import dev.rsl.core.TypeText;

import java.util.List;

import static dev.rsl.lang.Values.*;

/** Runtime checks for concrete builtin types after type and constant substitution. */
final class ValueTypes {
    private ValueTypes() {}

    static Object convert(Object value, String type, boolean explicit) {
        return convert(value,type,explicit,ValueTypes::convert);
    }

    static Object convert(Object value, String type, boolean explicit, Aggregates.Conversion nested) {
        type = TypeText.writable(type);
        if (type.endsWith("]")) {
            int start = type.indexOf('[');
            Object result = nested.convert(value,type.substring(0,start),explicit);
            return checkedRange(result,type.substring(start+1,type.length()-1),ValueTypes::bound);
        }
        if (type.startsWith("Bits<") && type.endsWith(">")) {
            int width = integer(bound(type.substring(5,type.length()-1)));
            type = "Bits<"+width+">";
        } else if (type.startsWith("(") || type.endsWith(">") && !type.startsWith("Quantity<")) {
            return composite(value,type,explicit,nested);
        }
        return explicit ? Numbers.cast(value,type) : Numbers.check(value,type);
    }

    private static Object bound(String text) {
        return constant(Parser.parseExpression("<type>",text));
    }
    /** Reduce only the declared constant endpoints. Never infer bounds from a variable's current value. */
    static boolean provesRange(String from, String to) {
        int start = from.indexOf('[');
        if (start < 0 || !from.endsWith("]")) return false;
        String type = from.substring(0,start);
        if (!type.matches("U?Int(8|16|32|64)?|BigInt")) return false;
        String range = from.substring(start+1,from.length()-1);
        int split = range.indexOf("..");
        if (split < 0) return false;
        String lo = range.substring(0,split), hi = range.substring(split+2);
        try {
            if (!lo.isEmpty()) lo = whole(bound(lo)).toString();
            if (!hi.isEmpty()) hi = hi.charAt(0)+whole(bound(hi.substring(1))).toString();
            return Numbers.lossless(type+"["+lo+".."+hi+"]",to);
        } catch (IllegalArgumentException | UnsupportedOperationException | ArithmeticException unresolved) {
            return false;
        }
    }
    private static Object constant(Ast.Expr expr) {
        return switch (expr) {
            case Ast.Literal l -> literal(l);
            case Ast.Unary u -> unary(u.op(),constant(u.value()));
            case Ast.Binary b -> binary(b.op(),constant(b.left()),constant(b.right()));
            case Ast.Cast c -> cast(constant(c.value()),c.type());
            case Ast.Member m when m.target() instanceof Ast.Name n -> unit(n.name()+"."+m.name());
            case Ast.Call c when c.callee() instanceof Ast.Name n ->
                    builtin(n.name(),c.args().stream().map(arg -> constant(arg.value())).toList());
            default -> throw new UnsupportedOperationException("Unresolved constant " + expr);
        };
    }

    private static Object composite(Object value, String type, boolean explicit, Aggregates.Conversion nested) {
        String name = TypeText.base(type);
        List<String> types = TypeText.args(type);
        if (!name.equals("Optional") && !name.equals("Result")) {
            if (name.equals("Array") && types.size() == 2 && !types.getLast().matches("[0-9]+"))
                type = "Array<"+types.getFirst()+","+integer(bound(types.getLast()))+">";
            Object converted = Aggregates.convert(value,type,explicit,nested);
            return converted instanceof Aggregates.Typed ? converted : ValueShapes.typed(converted,type);
        }
        if (types.size() != (name.equals("Optional") ? 1 : 2)) throw invalid("type argument count",type);
        if (!(value instanceof Variant v)) throw invalid(type,value);
        if (name.equals("Optional")) {
            if (v.tag().equals("None") && v.items().isEmpty()) return new Variant("None",List.of(),type);
            if (!v.tag().equals("Some")) throw invalid(type,value);
        } else if (!v.tag().equals("Ok") && !v.tag().equals("Err")) throw invalid(type,value);
        if (v.items().size() != 1) throw invalid(type,value);
        Object payload = nested.convert(v.items().getFirst(),v.tag().equals("Err") ? types.getLast() : types.getFirst(),explicit);
        return new Variant(v.tag(),List.of(payload),type);
    }
}
