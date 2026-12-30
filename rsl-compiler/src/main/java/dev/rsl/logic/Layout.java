package dev.rsl.logic;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Pos;
import dev.rsl.lang.Ast;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Coordinates are local. As in the block registry, a diode's facing points toward its input. */
final class Layout {
    private final dev.rsl.route.WorkBudget budget=dev.rsl.route.WorkBudget.current();
    private final String instance;
    private final Map<String,PortContracts.Channel> channels;
    private final Map<Pos, Blueprint.Cell> cells = new LinkedHashMap<>();
    private final List<Blueprint.Port> ports = new ArrayList<>();
    private Blueprint.Source origin;
    private int baseY;

    void baseY(int offset) { baseY=offset; }

    Layout(String instance, Map<String,PortContracts.Channel> channels) {
        this.instance = instance;
        this.channels = channels;
    }

    void stage(Ast.Node node, String name, String operation) {
        var s = node.span();
        String path = instance.isEmpty() ? name : instance + "." + name;
        origin = new Blueprint.Source(s.file(), s.line(), s.column(), s.start(), s.end(),
                path, "logic." + operation, baseY==0 ? List.of(path, operation) :
                        List.of(path, operation, "busY="+(baseY+1)));
    }

    void put(int x, int y, int z, String block, Map<String, String> state) {
        if(budget!=null)budget.spend(dev.rsl.route.WorkBudget.Kind.PREPARATION,"logic template "+instance);
        var p = new Pos(x, y+baseY, z);
        var sources = new LinkedHashMap<String, Blueprint.Source>();
        sources.put("block", origin);
        for (String key : state.keySet()) sources.put(key, origin);
        var cell = new Blueprint.Cell(Blueprint.MAIN, p, "minecraft:" + block, state, instance, sources);
        if (cells.putIfAbsent(p, cell) != null)
            throw new IllegalStateException("Logic placement overlaps at " + p + " in " + instance);
    }

    void stone(int x, int y, int z) { put(x, y, z, "stone", Map.of()); }
    void wire(int x, int y, int z) {
        stone(x, y - 1, z);
        put(x, y, z, "redstone_wire", Map.of());
    }
    void line(int x, int y, int z, int endX, int endZ) {
        if (x != endX && z != endZ) throw new IllegalArgumentException("Dust runs must be axis-aligned");
        int dx = Integer.compare(endX, x), dz = Integer.compare(endZ, z);
        for (;;) {
            wire(x, y, z);
            if (x == endX && z == endZ) return;
            x += dx;
            z += dz;
        }
    }
    void repeater(int x, int y, int z, String facing, int delay) {
        stone(x, y - 1, z);
        put(x, y, z, "repeater", Map.of("facing", facing, "delay", Integer.toString(delay)));
    }
    void comparator(int x, int y, int z, String facing, String mode) {
        stone(x, y - 1, z);
        put(x, y, z, "comparator", Map.of("facing", facing, "mode", mode));
    }
    void torch(int x, int y, int z, String facing) {
        put(x, y, z, "redstone_wall_torch", Map.of("facing", facing));
    }
    void port(Ast.Port p, int x, int y, int z, String face) {
        port(p.name(), x, y, z, face);
    }
    void port(String name, int x, int y, int z, String face) {
        ports.add(channels.get(name).place(name,Blueprint.MAIN,new Pos(x,y+baseY,z),face,instance));
    }
    Synthesizer.Template finish(JsonObject logic) {
        var inputs=new JsonObject();
        for(var pin:ports)if(pin.direction().equals("input"))
            inputs.addProperty(pin.name(),minimumPower(pin.pos()));
        logic.add("minimumInputPower",inputs);
        return new Synthesizer.Template(List.copyOf(cells.values()), ports, logic);
    }

    /** A diode regenerates the signal. Every connected dust tap before that first
     *  regeneration must still see at least one power unit at the lowest valid input. */
    private int minimumPower(Pos start) {
        var queue=new ArrayDeque<Pos>();
        var distance=new LinkedHashMap<Pos,Integer>();
        queue.add(start);
        distance.put(start,1);
        int required=1;
        while(!queue.isEmpty()) {
            Pos at=queue.removeFirst();
            int power=distance.get(at);
            required=Math.max(power,required);
            var c=cells.get(at);
            if(c==null || !c.block().equals("minecraft:redstone_wire"))continue;
            for(String direction:List.of("+X","-X","+Z","-Z")) {
                Pos side=at.add(Pos.dir(direction));
                var next=cells.get(side);
                if(next==null)side=side.add(0,-1,0);
                else if(next.block().equals("minecraft:stone") && !cells.containsKey(at.add(0,1,0)))
                    side=side.add(0,1,0);
                next=cells.get(side);
                if(next!=null && next.block().equals("minecraft:redstone_wire") &&
                        distance.putIfAbsent(side,power+1)==null)queue.addLast(side);
            }
        }
        if(required>15)throw new IllegalArgumentException("WIRE_STRENGTH 输入 "+start.key()+" 首段粉线无法驱动");
        return required;
    }
}
