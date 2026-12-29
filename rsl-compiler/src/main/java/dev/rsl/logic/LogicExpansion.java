package dev.rsl.logic;

import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Eval;
import dev.rsl.lang.Values;

import java.util.*;

import static dev.rsl.logic.Synthesizer.error;

/** Specialize generation expressions before lowering wires. A selector with a wire test retains both arms. */
final class LogicExpansion {
    private final Eval eval;
    private final Map<String,Object> constants;
    private final List<Stmt> body=new ArrayList<>();
    private int serial;

    LogicExpansion(Eval eval,Map<String,Object> constants) {
        this.eval=eval;
        this.constants=constants;
    }

    Block expand(Block logic,Set<String> ports) {
        var frame=new Frame();
        for(String p:ports)frame.wires.put(p,p);
        frame.statements(logic.body(),body);
        return new Block("logic",null,List.copyOf(body),logic.span());
    }

    private final class Frame {
        final Map<String,Object> vars;
        final Map<String,String> wires;
        final Set<String> locals=new HashSet<>();
        final boolean nested;

        Frame() {
            vars=new LinkedHashMap<>(constants);
            wires=new LinkedHashMap<>();
            nested=false;
        }
        Frame(Frame parent) {
            vars=new LinkedHashMap<>(parent.vars);
            wires=new LinkedHashMap<>(parent.wires);
            nested=true;
        }

        String declare(Binding b) {
            if(!locals.add(b.name()) || !nested && (wires.containsKey(b.name()) || vars.containsKey(b.name())))
                throw error(b,"DUPLICATE "+b.name());
            String id=nested?b.name()+"$"+serial++:b.name();
            wires.put(b.name(),id);
            vars.remove(b.name());
            return id;
        }
        void statements(List<Stmt> statements,List<Stmt> out) {
            for(var s:statements)if(s instanceof Binding b && b.kind().equals("state"))declare(b);
            for(var s:statements)switch(s) {
                case Binding b -> {
                    if(b.kind().equals("state")) {
                        if(wired(b.value()))throw error(b,"REGISTER_INIT 初始值需要已定常量");
                        out.add(new Binding(b.kind(),wires.get(b.name()),declaredType(b),expr(b.value()),b.span()));
                    } else if(Set.of("let","const").contains(b.kind()) && !wired(b.value())) {
                        Object value=eval.binding(b,vars);
                        if(!locals.add(b.name()) || !nested && (wires.containsKey(b.name()) || vars.containsKey(b.name())))
                            throw error(b,"DUPLICATE "+b.name());
                        wires.remove(b.name());
                        vars.put(b.name(),value);
                    } else if(b.kind().equals("let")) {
                        Expr value=expr(b.value());
                        String type=declaredType(b);
                        String id=declare(b);
                        body.add(new Binding("let",id,type,value,b.span()));
                    } else throw error(b,"LOGIC_BINDING "+b.kind()+" 不能依赖线路");
                }
                case Assign a -> out.add(new Assign(target(a.target()),expr(a.value()),a.span()));
                case If c -> {
                    boolean take=Values.bool(generation(c.condition()));
                    new Frame(this).statements(take?c.thenBody():c.elseBody(),out);
                }
                case For f -> {
                    Object values=generation(f.iterable());
                    if(values instanceof Map<?,?> m)values=m.keySet();
                    if(!(values instanceof Iterable<?> series))throw error(f,"ITERABLE 需要有限集合");
                    for(Object item:series) {
                        var child=new Frame(this);
                        child.wires.remove(f.name());
                        child.vars.put(f.name(),item);
                        child.locals.add(f.name());
                        child.statements(f.body(),out);
                    }
                }
                case Block b when b.kind().equals("generate") -> new Frame(this).statements(b.body(),out);
                case Block b when Set.of("on","timing").contains(b.kind()) -> {
                    var rows=new ArrayList<Stmt>();
                    new Frame(this).statements(b.body(),rows);
                    out.add(new Block(b.kind(),expr(b.subject()),List.copyOf(rows),b.span()));
                }
                default -> throw error(s,"LOGIC_STATEMENT 该语句不能生成逻辑网络");
            }
        }

        private String declaredType(Binding b) {
            return b.type()==null?null:eval.resolveType(b.type(),vars);
        }

        private Expr target(Expr e) {
            if(e instanceof Name n)return new Name(wires.getOrDefault(n.name(),n.name()),n.span());
            if(e instanceof Index i)return new Index(target(i.target()),i.indices().stream().map(this::expr).toList(),i.span());
            throw error(e,"LOGIC_TARGET 需要已声明的端口或状态");
        }
        private Object generation(Expr e) {
            if(wired(e))throw error(e,"LOGIC_STAGE 生成条件和下标不能依赖运行线路");
            return eval.eval(e,vars);
        }
        private boolean wired(Expr e) {
            return switch(e) {
                case null -> false;
                case Literal ignored -> false;
                case Name n -> wires.containsKey(n.name());
                case Unary u -> wired(u.value());
                case Binary b -> wired(b.left()) || wired(b.right());
                case Conditional c -> wired(c.condition()) || wired(c.ifTrue()) || wired(c.ifFalse());
                case Member m -> wired(m.target());
                case Index i -> wired(i.target()) || i.indices().stream().anyMatch(this::wired);
                case Call c -> wired(c.callee()) || c.args().stream().anyMatch(a->wired(a.value()));
                case Cast c -> wired(c.value());
                case Generic g -> wired(g.target());
                case Tuple t -> t.items().stream().anyMatch(this::wired);
                case ArrayLiteral a -> a.items().stream().anyMatch(this::wired);
                case Lambda l -> wired(l.body());
                case Match m -> wired(m.subject()) || m.arms().stream().anyMatch(a->wired(a.value()));
            };
        }

        private Expr expr(Expr e) {
            if(e instanceof Literal)return e;
            if(e instanceof Tuple t)return new Tuple(t.items().stream().map(this::expr).toList(),t.span());
            if(e instanceof Conditional c && !wired(c.condition()))
                return expr(Values.bool(generation(c.condition())) ? c.ifTrue() : c.ifFalse());
            if(!wired(e)) {
                Object value=eval.eval(e,vars);
                String id="$constant"+serial++;
                constants.put(id,value);
                return new Name(id,e.span());
            }
            return switch(e) {
                case Name n -> new Name(wires.get(n.name()),n.span());
                case Unary u -> new Unary(u.op(),expr(u.value()),u.span());
                case Binary b -> new Binary(b.op(),expr(b.left()),expr(b.right()),b.span());
                case Conditional c -> new Conditional(expr(c.condition()),expr(c.ifTrue()),expr(c.ifFalse()),c.span());
                case Index i -> new Index(expr(i.target()),i.indices().stream().map(this::expr).toList(),i.span());
                case Call c when c.callee() instanceof Generic g && g.target() instanceof Name n
                        && n.name().equals("Bits") && g.types().size()==1 && c.args().size()==1 ->
                        new Cast(expr(c.args().getFirst().value()),eval.resolveType("Bits<"+g.types().getFirst()+">",vars),c.span());
                case Call c -> new Call(c.callee(),c.args().stream().map(a->new Arg(a.name(),expr(a.value()),a.span())).toList(),c.span());
                case Cast c -> new Cast(expr(c.value()),eval.resolveType(c.type(),vars),c.span());
                default -> throw error(e,"LOGIC_OPERATOR 需要先采样或显式可综合原语");
            };
        }
    }
}
