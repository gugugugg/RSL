package dev.rsl.lang;

import dev.rsl.lang.Ast.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static dev.rsl.lang.Values.*;

/** Rebuild the changed path. Other immutable branches and instance identities stay shared. */
final class ValuePath {
    private record Step(String field, Expr index, Span span) {}
    private final Eval eval;
    private final Map<String,Object> vars;
    private final List<Step> steps=new ArrayList<>();

    private ValuePath(Eval eval, Map<String,Object> vars) {
        this.eval=eval;
        this.vars=vars;
    }

    static void assign(Eval eval, Assign assignment, Map<String,Object> vars, Map<String,String> mutable) {
        ValuePath path=new ValuePath(eval,vars);
        String root=path.collect(assignment.target());
        if (!mutable.containsKey(root)) throw new SyntaxError(assignment.target().span(),root+" 不可写，只有 var 可以修改普通值");
        try {
            Object current=vars.get(root);
            String declared=mutable.get(root);
            String type=declared==null ? Eval.typeOf(current) : eval.resolveType(declared,vars);
            Object next=path.update(current,type,0,assignment.value());
            vars.put(root,next);
        } catch (SyntaxError error) {
            throw error;
        } catch (IllegalArgumentException | IndexOutOfBoundsException | ArithmeticException error) {
            throw new SyntaxError(assignment.span(),error.getMessage());
        }
    }

    private String collect(Expr expr) {
        return switch (expr) {
            case Name n -> n.name();
            case Member m -> {
                String root=collect(m.target());
                steps.add(new Step(m.name(),null,m.span()));
                yield root;
            }
            case Index i -> {
                String root=collect(i.target());
                for (Expr sub : i.indices()) steps.add(new Step(null,sub,sub.span()));
                yield root;
            }
            case Call c when c.callee() instanceof Member m && m.name().equals("at") && c.args().size()==1 -> {
                String root=collect(m.target());
                Expr index=c.args().getFirst().value();
                steps.add(new Step(null,index,index.span()));
                yield root;
            }
            default -> throw new SyntaxError(expr.span(),"需要可写的变量、字段或下标");
        };
    }

    private Object update(Object current, String type, int depth, Expr rhs) {
        if (depth==steps.size()) return eval.check(eval.eval(rhs,vars),type);
        Step step=steps.get(depth);
        if (type.startsWith("readonly ")) throw new SyntaxError(step.span,"只读路径不能写入");
        if (current instanceof Eval.Struct record && step.field!=null) {
            String fieldType=eval.fieldType(record,step.field);
            var fields=new LinkedHashMap<>(record.fields());
            fields.put(step.field,update(fields.get(step.field),fieldType,depth+1,rhs));
            return new Eval.Struct(record.type(),fields);
        }
        Object key=step.field!=null ? step.field : eval.eval(step.index,vars);
        var args=Eval.typeArgs(type);
        if (current instanceof List<?> items && step.field==null) {
            int index=integer(key);
            Object old=items.get(index);
            String element=Eval.base(type).equals("Tuple") ? args.get(index) : args.getFirst();
            var copy=new ArrayList<Object>(items);
            copy.set(index,update(old,element,depth+1,rhs));
            return ValueShapes.typed(copy,type);
        }
        if (current instanceof Map<?,?> map) {
            Object checked=mapKey(map,eval.check(key,args.getFirst()));
            if (!map.containsKey(checked) && depth+1<steps.size()) throw new SyntaxError(step.span,"Missing key "+checked);
            var copy=new LinkedHashMap<Object,Object>(map);
            copy.put(checked,update(map.get(checked),args.getLast(),depth+1,rhs));
            return ValueShapes.typed(copy,type);
        }
        throw new SyntaxError(step.span,"不能经此路径修改 "+type);
    }
}
