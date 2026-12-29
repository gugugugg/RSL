package dev.rsl.logic;

import dev.rsl.core.Json;
import dev.rsl.lang.Ast;
import dev.rsl.lang.Values;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static dev.rsl.logic.Synthesizer.error;
import static dev.rsl.logic.Synthesizer.port;

/** Synchronous wrapping increment with active-high synchronous reset. */
final class Counter {
    private Counter() {}

    static Optional<Synthesizer.Template> match(Ast.Decl decl, Ast.Block logic, Map<String, Ast.Port> ports,
                                      Map<String, Object> args, String instance,Map<String,PortContracts.Channel> channels) {
        Ast.Binding state = null;
        Ast.Block timing = null, update = null;
        Ast.Assign output = null;
        for (var stmt : logic.body()) {
            if (stmt instanceof Ast.Binding b && b.kind().equals("state") && state == null) state = b;
            else if (stmt instanceof Ast.Block b && b.kind().equals("timing") && timing == null) timing = b;
            else if (stmt instanceof Ast.Block b && b.kind().equals("on") && update == null) update = b;
            else if (stmt instanceof Ast.Assign a && output == null) output = a;
            else return Optional.empty();
        }
        if (state == null || update == null || timing == null || output == null || ports.size() != 3)
            return Optional.empty();
        String type = state.type().replace(" ", "");
        if (!type.startsWith("Bits<") || !type.endsWith(">") || !literal(state.value(), "0"))
            return Optional.empty();
        String widthExpr = type.substring(5, type.length() - 1);
        int width = resolveWidth(decl, args, widthExpr);
        if (width < 1 || width > 4)return Optional.empty();
        var clk = port(ports, rising(update), "input", "Clock");
        if (!name(rising(timing), clk.name())) throw error(timing, "Timing and register clocks differ");
        var contract = ClockContracts.timing(timing,args);
        if (update.body().size() != 1 || !(update.body().getFirst() instanceof Ast.Assign next)
                || !name(next.target(), state.name()) || !(next.value() instanceof Ast.Conditional mux)
                || !literal(mux.ifTrue(), "0") || !(mux.ifFalse() instanceof Ast.Call add)
                || !name(add.callee(), "addWrap") || add.args().size() != 2
                || !name(add.args().get(0).value(), state.name()) || !literal(add.args().get(1).value(), "1"))
            return Optional.empty();
        if(!(mux.condition() instanceof Ast.Name r) || !ports.containsKey(r.name())
                || !ports.get(r.name()).type().replace(" ","").equals("Signal<Bool>")
                || !(output.target() instanceof Ast.Name o) || !ports.containsKey(o.name())
                || !ports.get(o.name()).type().replace(" ","").equals("Signal<"+type+">")
                || !name(output.value(),state.name()))return Optional.empty();
        var reset = port(ports, mux.condition(), "input", "Signal<Bool>");
        var count = port(ports, output.target(), "output", "Signal<" + type + ">");
        try {
            ClockContracts.satisfy(contract,Map.of("setup",2,"hold",2,"validAfter",8,"minPeriod",12,"minHigh",5,"minLow",5));
        } catch(IllegalArgumentException ex) { throw error(timing,ex.getMessage()); }

        var layout = new Layout(instance,channels);
        distributor(layout, clk, reset, update, mux);
        var toggles = new ArrayList<>();
        for (int i = 0; i < width; i++) {
            bit(layout, i, i + 1 < width, state, count, output, mux, add);
            var lower = new ArrayList<Integer>();
            for (int j = 0; j < i; j++) lower.add(j);
            toggles.add(Json.obj("bit", i, "normalAllSet", lower, "resetIfSet", i,
                    "storage", List.of(6 * i, 5, 6), "output", count.name() + "[" + i + "]"));
        }
        return Optional.of(layout.finish(Json.obj("kind", "counter", "instance", instance, "width", width,
                "clock", clk.name(), "edge", "rising", "reset", reset.name(), "state", state.name(),
                "initial", 0, "next", Json.obj("op", "mux", "select", reset.name(), "true", 0,
                        "false", Json.obj("op", "addWrap", "lhs", state.name(), "rhs", 1, "width", width)),
                "implementation", "parallelCopperToggle", "toggleInputs", toggles,
                "timingGt", contract, "estimatedStorageGt", 6, "estimatedOutputGt", 8,
                "pulseGt", 4, "minHighGt", 5, "minLowGt", 5, "warmupGt", 24)));
    }

    private static int resolveWidth(Ast.Decl decl, Map<String, Object> args, String key) {
        if (key.matches("[0-9]+")) return Integer.parseInt(key);
        if (args.containsKey(key)) return Values.integer(args.get(key));
        for (var param : decl.params()) {
            if (param.name().equals(key) && param.defaultValue() instanceof Ast.Literal initial)
                return Values.integer(Values.literal(initial));
        }
        throw error(decl, "No value for register width " + key);
    }

    private static boolean literal(Ast.Expr expr, String text) {
        return expr instanceof Ast.Literal n && n.kind().equals("int") && n.unit().isEmpty() && n.text().equals(text);
    }
    private static boolean name(Ast.Expr expr, String key) {
        return expr instanceof Ast.Name n && n.name().equals(key);
    }
    private static Ast.Expr rising(Ast.Block edge) {
        if (edge.subject() instanceof Ast.Call call && name(call.callee(), "rising") && call.args().size() == 1)
            return call.args().getFirst().value();
        throw error(edge, "Expected a rising clock edge");
    }

    // The delayed copy of clk suppresses both subtractors after 4gt, even if clk stays high.
    // The other side enables exactly one output bus from the sampled synchronous reset.
    private static void distributor(Layout b, Ast.Port clk, Ast.Port reset, Ast.Block update, Ast.Conditional mux) {
        b.stage(clk, clk.name(), "clock.fanout");
        b.line(9, 2, 4, 9, 8);
        b.wire(8, 2, 6);
        b.line(7, 2, 3, 7, 9);
        b.port(clk, 9, 2, 6, "+X");
        b.stage(reset, reset.name(), "reset.select");
        b.line(14, 2, 3, 14, 9);
        b.line(11, 2, 3, 13, 3);
        b.repeater(10, 2, 3, "east", 1);
        b.wire(13, 2, 9);
        b.stone(12, 2, 9);
        b.torch(11, 2, 9, "west");
        b.wire(10, 2, 9);
        b.port(reset, 14, 2, 6, "+X");
        for (int sign : new int[]{-1, 1}) {
            String facing = sign == -1 ? "south" : "north";
            String branch = sign == -1 ? "increment" : "clear";
            b.stage(update, clk.name(), "edge." + branch);
            b.repeater(8, 2, 6 + 3 * sign, "west", 2);
            b.comparator(9, 2, 6 + 3 * sign, facing, "subtract");
            b.wire(9, 2, 6 + 4 * sign);
            b.repeater(9, 2, 6 + 5 * sign, facing, 1);
            b.stage(mux, reset.name(), "bus." + branch);
            b.line(0, 2, 6 + 6 * sign, 18, 6 + 6 * sign);
        }
    }

    private static void bit(Layout b, int i, boolean forward, Ast.Binding state, Ast.Port count,
                            Ast.Assign output, Ast.Conditional mux, Ast.Call add) {
        int x = 6 * i;
        String q = state.name() + "[" + i + "]";
        String out = count.name() + "[" + i + "]";
        b.stage(state, q, "register.toggle");
        b.put(x, 5, 6, "waxed_copper_bulb", Map.of("lit", "false", "powered", "false"));
        for (int sign : new int[]{-1, 1}) {
            b.stage(mux, q, sign == -1 ? "toggle.ifCarry" : "toggle.ifSet");
            b.wire(x, 3, 6 + 5 * sign);
            b.wire(x, 4, 6 + 4 * sign);
            b.wire(x, 5, 6 + 3 * sign);
            b.wire(x, 5, 6 + 2 * sign);
            b.comparator(x, 5, 6 + sign, sign == -1 ? "north" : "south", "subtract");
        }
        b.stage(output, out, "register.read");
        b.comparator(x + 1, 5, 6, "west", "compare");
        b.stone(x + 2, 5, 6);
        b.wire(x + 3, 5, 6);
        b.port(out, x + 3, 5, 6, "+X");

        // A zero bit blocks its own reset pulse and all higher increment pulses.
        b.stage(mux, q, "register.invert");
        b.torch(x + 2, 5, 7, "south");
        b.wire(x + 1, 5, 7);
        if (!forward) return;
        b.stage(add, q, "carry.inhibit");
        b.wire(x + 2, 7, 7);
        b.wire(x + 2, 7, 5);
        b.wire(x + 3, 7, 5);
        b.wire(x + 4, 6, 5);
        b.wire(x + 5, 5, 5);
        // Glass keeps the prefix bus from powering a bulb or readout underneath it.
        for (int u = i == 0 ? x + 2 : x - 3; u <= x + 2; u++) {
            b.put(u, 6, 6, "glass", Map.of());
            if (u == x - 2) b.put(u, 7, 6, "repeater", Map.of("facing", "west", "delay", "1"));
            else b.put(u, 7, 6, "redstone_wire", Map.of());
        }
    }
}
