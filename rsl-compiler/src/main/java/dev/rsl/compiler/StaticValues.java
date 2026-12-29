package dev.rsl.compiler;

import dev.rsl.compiler.SemanticChecks.Scope;
import dev.rsl.core.Aggregates;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Parser;
import dev.rsl.lang.Values;

import java.math.BigInteger;
import java.util.Set;

import static dev.rsl.compiler.Sources.error;

/** Proofs about literal values and immutable bindings. Never invoke user code or report a computation failure. */
final class StaticValues {
    private StaticValues() {}
    private static final Set<String> OPERATIONS=Set.of("+","-","*","/","div","%","==","!=","<","<=",">",">=","&","|","^");

    static Object known(Scope scope, Expr e) {
        try {
            return switch (e) {
                case Literal literal -> Values.literal(literal);
                case Name n -> scope.known(n.name());
                case Member m when m.target() instanceof Name n && scope.lookup(n.name())==null &&
                        (n.name().equals("wall") || n.name().equals("unit")) -> Values.unit(n.name()+"."+m.name());
                case Unary u -> {
                    Object x=known(scope,u.value());
                    yield x==null ? null : Values.unary(u.op(),x);
                }
                case Binary b -> {
                    if (!OPERATIONS.contains(b.op())) yield null;
                    Object x=known(scope,b.left()), y=known(scope,b.right());
                    yield x==null || y==null ? null : Values.binary(b.op(),x,y);
                }
                case Cast c -> {
                    Object x=known(scope,c.value());
                    yield x==null || !c.type().matches("U?Int(8|16|32|64)?|BigInt|Float(32|64)?|Power|PositiveInt")
                            ? null : Values.cast(x,c.type());
                }
                default -> null;
            };
        } catch (IllegalArgumentException | ArithmeticException unknown) {
            // An untaken division by zero or fixed-width overflow must remain unevaluated.
            return null;
        }
    }

    static BigInteger integer(Scope s, Expr e) {
        Object value=known(s,e);
        if (!(value instanceof Number)) return null;
        try { return Values.whole(value); }
        catch (IllegalArgumentException nonIntegral) { return null; }
    }
    static Integer index(Scope s, Expr e) {
        BigInteger n=integer(s,e);
        return n==null || n.bitLength()>31 ? null : n.intValueExact();
    }

    /** Check an entry into a typed slot, separately from computing the expression assigned to it. */
    static Object checked(Scope s, Node site, Object value, SemanticType target) {
        if (value==null || target.literal() || !(target.number() || target.quantity() || target.bits())) return null;
        if (target.bits() && !target.width().matches("[0-9]+")) return null;
        try {
            String base=target.bits() ? target.toString().replace("readonly ","") : target.name;
            Object converted=Values.check(value,base);
            if (target.range.isEmpty()) return converted;
            String range=target.range.substring(1,target.range.length()-1);
            int split=range.indexOf("..");
            String lo=range.substring(0,split), hi=range.substring(split+2);
            if (!lo.isEmpty()) {
                Object lower=known(s,Parser.parseExpression(site.span().file(),lo));
                if (lower!=null) Values.checkedRange(converted,lo+"..",ignored -> lower);
            }
            if (!hi.isEmpty()) {
                Object upper=known(s,Parser.parseExpression(site.span().file(),hi.substring(1)));
                if (upper!=null) Values.checkedRange(converted,".."+hi,ignored -> upper);
            }
            return converted;
        } catch (IllegalArgumentException | ArithmeticException ex) {
            throw error(site,"VALUE_RANGE","值 "+value+" 不能进入 "+target+"，"+ex.getMessage());
        }
    }

    static void validate(Scope s, Expr e, SemanticType target) {
        if (target==null || target.literal()) return;
        if (e instanceof Conditional c) {
            validate(s,c.ifTrue(),target);
            validate(s,c.ifFalse(),target);
        } else if (e instanceof Match m) {
            for (var arm:m.arms()) {
                Scope local=s.nested();
                if (arm.pattern() instanceof Call pattern) for (Arg a:pattern.args()) {
                    if (a.value() instanceof Name n) local.bind(n.name(),SemanticType.HOLE,n,"pattern");
                }
                validate(local,arm.value(),target);
            }
        } else if (e instanceof ArrayLiteral a && target.oneOf("Array","List")) {
            for (Expr item:a.items()) validate(s,item,target.arg(0));
        } else if (e instanceof Tuple t && target.is("Tuple")) {
            for (int i=0;i<t.items().size();i++) validate(s,t.items().get(i),target.arg(i));
        } else if (e instanceof Call c && c.callee() instanceof Name name && c.args().size()==1 &&
                (target.is("Optional") && name.name().equals("Some") ||
                 target.is("Result") && Set.of("Ok","Err").contains(name.name()))) {
            validate(s,c.args().getFirst().value(),target.arg(name.name().equals("Err")?1:0));
        } else if (target.number() || target.bits() || target.quantity()) {
            checked(s,e,known(s,e),target);
        }
    }

    static boolean nonEmpty(Scope s, Expr value, SemanticType type) {
        if (type.is("Array")) {
            SemanticType size=type.arg(1);
            if (size.concreteLength()) return !size.is("#0");
            return s.positive(size.name.substring(1));
        }
        if (!type.is("Range")) return false;
        if (value instanceof Name n) return Boolean.TRUE.equals(s.known(n.name()));
        Binary step=value instanceof Binary b && b.op().equals("step") ? b : null;
        Expr bounds=step==null ? value : step.left();
        if (!(bounds instanceof Binary r) || !Set.of("..=","..<").contains(r.op())) return false;
        Object lo=known(s,r.left()), hi=known(s,r.right());
        Object stride=step==null ? null : known(s,step.right());
        if (lo==null || hi==null || step!=null && stride==null) return false;
        try { return !Aggregates.range(lo,hi,r.op().equals("..="),stride).isEmpty(); }
        catch (IllegalArgumentException | ArithmeticException unknown) { return false; }
    }
}
