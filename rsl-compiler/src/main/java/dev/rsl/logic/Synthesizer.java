package dev.rsl.logic;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.lang.Ast;
import dev.rsl.lang.Eval;
import dev.rsl.lang.SyntaxError;
import dev.rsl.lang.Values;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Matches typed logic graphs to physical vanilla circuits. Names come from the source declarations. */
public final class Synthesizer {
    private Synthesizer() {}

    public record Template(List<Blueprint.Cell> cells, List<Blueprint.Port> ports, JsonObject logic) {
        public Template {
            cells = List.copyOf(cells);
            ports = List.copyOf(ports);
        }
    }

    public static Template synthesize(Ast.Decl decl, Map<String, Object> args, String instance) {
        return synthesize(decl,args,instance,new Eval(Map.of(),decl.span().file()));
    }

    private record Network(Ast.Block logic, LogicGraph graph, StatePlan storage) {}

    /** Keep source order around the logic block. The owning frame evaluates the fixed construction. */
    public record Plan(List<Ast.Stmt> before,Ast.Decl circuit,List<Ast.Stmt> after) {}

    public static Plan plan(Ast.Decl decl) {
        var before=new ArrayList<Ast.Stmt>();
        var circuit=new ArrayList<Ast.Stmt>();
        var after=new ArrayList<Ast.Stmt>();
        var fixed=before;
        for(var stmt:decl.body()) {
            if(stmt instanceof Ast.Block b && b.kind().equals("logic")) {
                circuit.add(stmt);
                fixed=after;
            } else if(stmt instanceof Ast.Port || stmt instanceof Ast.Block b &&
                    (b.kind().equals("requires") || b.kind().equals("readonly") && b.body().getFirst() instanceof Ast.Port)) {
                circuit.add(stmt);
            } else fixed.add(stmt);
        }
        if(before.isEmpty() && after.isEmpty())return new Plan(List.of(),decl,List.of());
        var net=new Ast.Decl(decl.kind(),decl.name(),decl.exported(),decl.generics(),decl.params(),decl.returnType(),
                decl.target(),decl.environment(),List.copyOf(circuit),decl.span());
        return new Plan(List.copyOf(before),net,List.copyOf(after));
    }

    /** Called only on the selected path, including iterations and nested generation blocks. */
    public static void checkFixed(Ast.Stmt stmt) {
        if(stmt instanceof Ast.If || stmt instanceof Ast.For || stmt instanceof Ast.Assign || stmt instanceof Ast.CellBatch || stmt instanceof Ast.Anchor)return;
        if(stmt instanceof Ast.Binding b && Set.of("let","const","var","bind").contains(b.kind()))return;
        if(stmt instanceof Ast.Command c && Set.of("fill","clear","reserve","require","wire").contains(c.kind()))return;
        if(stmt instanceof Ast.Place p && p.mode().equals("fixed"))return;
        if(stmt instanceof Ast.Block b && Set.of("generate","policy").contains(b.kind()))return;
        throw error(stmt,"LOGIC_BUILD 逻辑体外可声明固定格、固定实例、手工线和绑定，自动放置或连接请在外层组合");
    }

    /** Validate the behavior even if an independently placed implementation wins selection. */
    public static void checkContract(Ast.Decl decl,Map<String,Object> args,Eval eval) {
        network(decl,args,eval);
    }

    /** Closed netlist passed from logic to physical template selection. */
    public record GateNode(String kind,String name,int a,int b,Ast.Span source) {}
    public record OutputPin(String name,int id,Ast.Span source) {}
    public record Prepared(Ast.Block logic,Map<String,Ast.Port> ports,Map<String,PortContracts.Channel> channels,
                           List<GateNode> nodes,List<OutputPin> outputs,List<LogicGraph.Selector> selectors,StatePlan state,
                           List<LogicOrigins.Symbol> symbols,List<LogicGraph.Rom> roms) {
        public Prepared(Ast.Block logic,Map<String,Ast.Port> ports,Map<String,PortContracts.Channel> channels,
                        List<GateNode> nodes,List<OutputPin> outputs,List<LogicGraph.Selector> selectors,StatePlan state) {
            this(logic,ports,channels,nodes,outputs,selectors,state,null,List.of());
        }
    }

    public static Prepared prepare(Ast.Decl decl,Map<String,Object> args,Eval eval) {
        var network=network(decl,args,eval);
        var graph=network.graph();
        var nodes=graph.nodes.stream().map(n->new GateNode(n.kind(),n.name(),n.a(),n.b(),n.origin().span())).toList();
        var outputs=graph.outputs.stream().map(o->new OutputPin(o.name(),o.id(),o.origin().span())).toList();
        return new Prepared(network.logic(),graph.ports,graph.channels,nodes,outputs,graph.selectors,network.storage(),graph.symbols,graph.roms.isEmpty()?null:List.copyOf(graph.roms));
    }

    public static Template synthesize(Ast.Decl decl, Map<String, Object> args, String instance, Eval eval) {
        return lower(decl,instance,network(decl,args,eval));
    }

    public static Template lower(Ast.Decl decl,Map<String,Object> args,String instance,Prepared program) {
        return lower(decl,instance,new Network(program.logic(),new LogicGraph(program,args),program.state()));
    }

    public record Alternatives(Map<String,Template> templates,Map<String,String> rejected) {}

    /** A compact match is an option. A general NAND realization stays available for a different site. */
    public static Alternatives alternatives(Ast.Decl decl,Map<String,Object> args,String instance,Prepared program) {
        return alternatives(decl,args,instance,program,false);
    }

    public static Alternatives alternatives(Ast.Decl decl,Map<String,Object> args,String instance,Prepared program,
                                             boolean constrained) {
        var graph=new LogicGraph(program,args);
        var options=new LinkedHashMap<String,Template>();
        var rejected=new LinkedHashMap<String,String>();
        if(program.state()!=null) {
            try {
                Counter.match(decl,program.logic(),graph.ports,graph.params,instance,graph.channels)
                        .ifPresent(template->options.put("parallelCopperToggle",template));
            } catch(IllegalArgumentException e) { rejected.put("parallelCopperToggle",e.getMessage()); }
        } else if(halfAdderShape(program.logic(),graph.ports)) {
            options.put("dualSubtractCarry",halfAdder(program.logic(),graph.ports,instance,graph.channels));
        }
        String generic=program.state()==null?"isolatedNand":"clockedCopperNand";
        try {
            options.put(generic,GateArray.lower(graph,instance,program.state()));
        } catch(IllegalArgumentException e) {
            if(options.isEmpty())throw e;
            rejected.put(generic,e.getMessage());
        }
        // An implementation with different contacts must not displace a valid
        // pinned one before the frame has checked fixed geometry and site limits.
        var selected=options.get(generic);
        if(selected!=null && graph.roms.isEmpty() && selected.logic().has("fabric") && (constrained ||
                program.ports().values().stream().anyMatch(p->p.at()!=null || p.face()!=null))) {
            try { options.put("stackedCopperNand",GateArray.stacked(graph,instance,program.state())); }
            catch(IllegalArgumentException e) { rejected.put("stackedCopperNand",e.getMessage()); }
        }
        options.replaceAll((name,template)->LogicOrigins.attach(template,graph,program.state()));
        return new Alternatives(java.util.Collections.unmodifiableMap(options),java.util.Collections.unmodifiableMap(rejected));
    }

    private static Template lower(Ast.Decl decl,String instance,Network net) {
        return LogicOrigins.attach(select(decl,instance,net),net.graph(),net.storage());
    }

    private static Template select(Ast.Decl decl,String instance,Network net) {
        var graph=net.graph();
        for(var p:graph.ports.values())if(p.at()!=null || p.face()!=null)
            throw error(p,"LOGIC_PORT 逻辑布局不能移动手工端口 "+p.name());
        if(net.storage()!=null) {
            var counter=Counter.match(decl,net.logic(),graph.ports,graph.params,instance,graph.channels);
            if(counter.isPresent())return counter.get();
            return GateArray.lower(graph,instance,net.storage());
        }
        if(halfAdderShape(net.logic(),graph.ports))return halfAdder(net.logic(),graph.ports,instance,graph.channels);
        return GateArray.lower(graph,instance);
    }

    private static Network network(Ast.Decl decl,Map<String,Object> args,Eval eval) {
        var ports = new LinkedHashMap<String, Ast.Port>();
        var channels=new LinkedHashMap<String,PortContracts.Channel>();
        var params=new LinkedHashMap<>(args);
        for(var p:decl.params())if(!params.containsKey(p.name()) && p.defaultValue()!=null) {
            if (dev.rsl.core.Semantics.isV4()) {
                var binding=new Ast.Binding("const",p.name(),p.type(),p.defaultValue(),p.span());
                params.put(p.name(),eval.binding(binding,params));
            } else if (p.defaultValue() instanceof Ast.Literal l) params.put(p.name(),Values.literal(l));
        }
        Ast.Block logic = null;
        for (var stmt : decl.body()) {
            boolean readonly=stmt instanceof Ast.Block b && b.kind().equals("readonly");
            if(readonly)stmt=((Ast.Block)stmt).body().getFirst();
            if(stmt instanceof Ast.Binding b && (b.kind().equals("const") || b.kind().equals("let"))) {
                params.put(b.name(),eval.binding(b,params));
                continue;
            }
            if (stmt instanceof Ast.Port p) {
                PortContracts.Type type;
                try { type=PortContracts.portType(eval.resolveType(p.type(),params),params); }
                catch(IllegalArgumentException e) { throw error(p,e.getMessage()); }
                var resolved=new Ast.Port(p.direction(),p.name(),type.name(),p.at(),p.face(),p.span());
                if(ports.putIfAbsent(p.name(),resolved)!=null)throw error(p,"DUPLICATE_PORT "+p.name());
                for(int i=0;i<type.width();i++)
                    channels.put(type.label(p.name(),i),new PortContracts.Channel(p.direction(),type,i,readonly));
                continue;
            }
            if (stmt instanceof Ast.Block b && b.kind().equals("logic")) {
                if (logic != null) throw error(b, "LOGIC_BLOCK 重复的 logic 块");
                logic = b;
                continue;
            }
            if(stmt instanceof Ast.Block b && b.kind().equals("requires"))continue;
            throw error(stmt,"LOGIC_BUILD 选择替代实现时无法保留规格内的构建语句，请在外层组合固定结构");
        }
        if (logic == null) throw error(decl, "LOGIC_BLOCK 缺少 logic 块");
        var expansion=new LogicExpansion(eval,params);
        logic=expansion.expand(logic,ports.keySet());
        var graph=new LogicGraph(logic,ports,params,channels);
        boolean stateful=logic.body().stream().anyMatch(s->s instanceof Ast.Binding b && b.kind().equals("state")
                || s instanceof Ast.Block);
        var state=stateful?StatePlan.lower(graph,logic):null;
        if(dev.rsl.core.Semantics.isV4())graph.symbols=LogicOrigins.capture(decl,expansion,graph);
        return new Network(logic,graph,state);
    }

    static IllegalArgumentException error(Ast.Node node, String message) {
        return new SyntaxError(node.span(),message);
    }

    private static boolean halfAdderShape(Ast.Block logic, Map<String,Ast.Port> ports) {
        if(ports.size()!=4 || logic.body().size()!=2)return false;
        var inputs=new java.util.HashSet<String>();
        var ops=new java.util.HashSet<String>();
        for(var p:ports.values()) {
            if(!p.type().replace(" ","").equals("Signal<Bool>"))return false;
            if(p.direction().equals("input"))inputs.add(p.name());
        }
        for(var stmt:logic.body()) {
            if(!(stmt instanceof Ast.Assign a) || !(a.value() instanceof Ast.Binary b) ||
                    !(b.left() instanceof Ast.Name left) || !(b.right() instanceof Ast.Name right) ||
                    left.name().equals(right.name()) || !inputs.equals(java.util.Set.of(left.name(),right.name())))return false;
            ops.add(b.op());
        }
        return ops.equals(java.util.Set.of("^","&"));
    }

    static Ast.Port port(Map<String, Ast.Port> ports, Ast.Expr key, String direction, String type) {
        if (!(key instanceof Ast.Name name)) throw error(key, "Expected a named " + direction);
        var p = ports.get(name.name());
        if (p == null || !p.direction().equals(direction) || !p.type().replace(" ", "").equals(type))
            throw error(key, "Expected " + direction + " " + name.name() + " of type " + type);
        if (p.at() != null || p.face() != null) throw error(p, "Cannot move a physically bound logic port");
        return p;
    }

    private record Gate(Ast.Port left, Ast.Port right, Ast.Port output, Ast.Binary expr) {}

    private static Template halfAdder(Ast.Block logic, Map<String, Ast.Port> ports, String instance,
                                      Map<String,PortContracts.Channel> channels) {
        var gates = new LinkedHashMap<String, Gate>();
        for (var stmt : logic.body()) {
            if (!(stmt instanceof Ast.Assign a) || !(a.value() instanceof Ast.Binary expr)
                    || !(expr.op().equals("^") || expr.op().equals("&"))) {
                throw error(stmt, "No physical implementation for this combinational expression");
            }
            var left = port(ports, expr.left(), "input", "Signal<Bool>");
            var right = port(ports, expr.right(), "input", "Signal<Bool>");
            var out = port(ports, a.target(), "output", "Signal<Bool>");
            if (left == right || gates.put(expr.op(), new Gate(left, right, out, expr)) != null)
                throw error(stmt, "Expected one XOR and one AND on two different inputs");
        }
        Gate xor = gates.get("^"), and = gates.get("&");
        if (ports.size() != 4 || xor == null || and == null || xor.output == and.output
                || !(xor.left == and.left && xor.right == and.right || xor.left == and.right && xor.right == and.left))
            throw error(logic, "Half adder requires distinct sum and carry outputs with the same two operands");

        var b = new Layout(instance,channels);
        b.stage(xor.left, xor.left.name(), "fanout");
        b.line(0, 1, 6, 5, 6);
        b.line(2, 1, 3, 2, 5);
        b.wire(5, 1, 5);
        b.wire(0, 1, 7);
        b.port(xor.left, 0, 1, 6, "-X");
        b.stage(xor.right, xor.right.name(), "fanout");
        b.line(3, 1, 0, 8, 0);
        b.line(6, 1, 1, 6, 3);
        b.line(8, 1, 1, 8, 7);
        b.wire(3, 1, 1);
        b.port(xor.right, 8, 1, 0, "+X");

        // Restore each side input to 15. The opposing main input may have attenuated on its branch.
        b.stage(xor.expr, xor.output.name(), "xor.subtract");
        b.repeater(5, 1, 4, "south", 1);
        b.repeater(3, 1, 2, "north", 1);
        b.comparator(3, 1, 3, "west", "subtract");
        b.comparator(5, 1, 3, "east", "subtract");
        b.wire(4, 1, 3);
        b.port(xor.output, 4, 1, 3, "+Z");

        b.stage(and.expr, and.output.name(), "and.invert-inputs");
        for (int x : new int[]{0, 8}) {
            b.repeater(x, 1, 8, "north", 1);
            b.stone(x, 1, 9);
            b.torch(x, 1, 10, "south");
        }
        b.stage(and.expr, and.output.name(), "and.nor");
        b.line(0, 1, 11, 8, 11);
        b.repeater(4, 1, 12, "north", 1);
        b.stone(4, 1, 13);
        b.torch(4, 1, 14, "south");
        b.wire(4, 1, 15);
        b.port(and.output, 4, 1, 15, "+Z");

        var inputs = List.of(xor.left.name(), xor.right.name());
        return b.finish(Json.obj("kind", "halfAdder", "instance", instance, "nodes", List.of(
                Json.obj("op", "xor", "in", inputs, "out", xor.output.name(), "implementation", "dualSubtract"),
                Json.obj("op", "and", "in", inputs, "out", and.output.name(), "implementation", "norOfInverses")),
                "estimatedSettleGt", 8, "warmupGt", 20));
    }
}
