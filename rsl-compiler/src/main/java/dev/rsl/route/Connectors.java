package dev.rsl.route;

import dev.rsl.logic.PortContracts;

import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.Cell;
import dev.rsl.core.Blueprint.Port;
import dev.rsl.core.Pos;
import java.util.*;

/** Media share the same layout occupancy and accounting. Dynamic transmission is measured in the world. */
public final class Connectors {
    private Connectors() {}
    public enum Role { MATERIAL, SUPPORT, CLEARANCE }
    public record Piece(Pos pos,String block,Map<String,String> state,Role role) {
        public Piece { state=Map.copyOf(state); }
        public static Piece block(Pos p,String id,Map<String,String> state) { return new Piece(p,id,state,Role.MATERIAL); }
        public static Piece floor(Pos p) { return new Piece(p,"minecraft:stone",Map.of(),Role.SUPPORT); }
        public static Piece clearance(Pos p) { return new Piece(p,Blueprint.RESERVED,Map.of(),Role.CLEARANCE); }
    }
    public record Request(Port from,Port to,String using,Map<Pos,Cell> installed,Layout.Region bounds,
                          Layout.Timing timing,WorkBudget budget) {
        public Request { installed=Collections.unmodifiableMap(installed); }
    }
    public record Plan(String implementation,List<Piece> pieces,List<String> conditions,
                       Integer estimatedGt,boolean redstoneTree) {
        public Plan {
            pieces=List.copyOf(pieces);
            conditions=List.copyOf(conditions);
        }
        public Plan(String implementation,List<Piece> pieces,List<String> conditions,Integer estimatedGt) {
            this(implementation,pieces,conditions,estimatedGt,false);
        }
    }
    @FunctionalInterface public interface Connector { Plan plan(Request request); }
    public static final class Registry {
        private final Map<String,Connector> connectors=new LinkedHashMap<>();
        public Registry register(String typeOrName,Connector connector) {
            connectors.put(key(typeOrName),Objects.requireNonNull(connector));
            return this;
        }
        public Plan plan(Request req) {
            PortContracts.checkConnector(req.from(),req.using());
            String selector=req.using()==null || req.using().equals("auto") ? req.from().type() : req.using();
            String exact=key(selector);
            var medium=PortContracts.type(req.from().type(),Map.of()).medium();
            if(medium==PortContracts.Medium.ANALOG && (exact.equals("redstone") || exact.equals("signal")
                    || selector.equals(req.from().type())))return analog(req);
            Connector connector=connectors.get(exact);
            if (connector==null) connector=connectors.get(exact.split("[<(]",2)[0]);
            if (connector==null) throw new IllegalArgumentException("No connector registered for " + selector
                    + " on " + req.from().name() + " -> " + req.to().name());
            return connector.plan(req);
        }
        private static String key(String text) { return text.strip().replace(" ","").toLowerCase(Locale.ROOT); }
    }
    public static Registry standard() {
        Registry registry=new Registry();
        for (String s:List.of("Signal","Redstone","Clock","Pulse")) {
            registry.register(s,r->{
                var medium=PortContracts.type(r.from().type(),Map.of()).medium();
                if(!Set.of(PortContracts.Medium.DIGITAL,PortContracts.Medium.PULSE,PortContracts.Medium.CLOCK).contains(medium))
                    throw new IllegalArgumentException("Redstone cannot transmit "+r.from().type());
                return new Plan("redstone",List.of(),List.of(),null,true);
            });
        }
        registry.register("Threshold",r->new Plan("Threshold(1)",List.of(),List.of(),2,true));
        for (String s:List.of("Item","Items","ItemStack","ItemFlow","Hopper")) registry.register(s,Connectors::hopper);
        for (String s:List.of("Entity","EntityFlow","Rail")) registry.register(s,Connectors::passage);
        for (String s:List.of("Fluid","Water","FluidFlow")) registry.register(s,Connectors::water);
        for (String s:List.of("Mechanical","Motion","Piston")) registry.register(s,Connectors::push);
        registry.register("Space",Connectors::space);
        registry.register("Region",Connectors::space);
        return registry;
    }

    private static final Pos DOWN=Pos.dir("-Y"),UP=Pos.dir("+Y");
    private record Channel(Pos axis,List<Pos> gaps) {}
    private static Channel aligned(Request req,boolean horizontal) {
        Pos axis=Pos.dir(req.from().face());
        if (horizontal && axis.y()!=0) throw new IllegalArgumentException("Horizontal path required");
        if (!axis.scale(-1).equals(Pos.dir(req.to().face()))) throw new IllegalArgumentException("Opposing faces required");
        return channel(req,req.from().outside(),axis);
    }
    private static Channel channel(Request req,Pos start,Pos axis) {
        Pos span=req.to().pos().sub(start);
        int distance=span.dot(axis);
        if (distance<0 || !axis.scale(distance).equals(span)) throw new IllegalArgumentException("No aligned corridor");
        List<Pos> points=new ArrayList<>();
        for (int i=0;i<distance;i++) {
            req.budget().spend(WorkBudget.Kind.EXPANSION,"medium " + req.from().name());
            points.add(start.add(axis.scale(i)));
        }
        return new Channel(axis,points);
    }
    private static String facing(Pos vector) {
        return switch (vector.axis()) {
            case "+X" -> "east"; case "-X" -> "west"; case "+Z" -> "south"; case "-Z" -> "north";
            case "+Y" -> "up"; case "-Y" -> "down"; default -> throw new AssertionError();
        };
    }
    private static Plan analog(Request req) {
        Channel lane=aligned(req,true);
        Cell src=req.installed().get(req.from().pos()),dst=req.installed().get(req.to().pos());
        if(src==null || dst==null || !LayoutWires.DUST.equals(dst.block()) ||
                !Set.of(LayoutWires.DUST,"minecraft:comparator").contains(src.block()))
            throw new IllegalArgumentException("Power requires an analog output and a dust receiver");
        if(lane.gaps().isEmpty() && LayoutWires.DUST.equals(src.block()))
            throw new IllegalArgumentException("Adjacent dust attenuates Power. Allow space for a comparator");
        if(src.block().equals("minecraft:comparator") && !facing(lane.axis().scale(-1)).equals(src.state().get("facing")))
            throw new IllegalArgumentException("Comparator output direction disagrees with "+req.from().name());
        var pieces=new ArrayList<Piece>();
        for (Pos p:lane.gaps()) {
            pieces.add(Piece.floor(p.add(DOWN)));
            pieces.add(Piece.block(p,"minecraft:comparator",Map.of("facing",facing(lane.axis().scale(-1)),
                    "mode","compare","powered","false")));
        }
        return new Plan("comparator-chain",pieces,List.of("no side input during analog transfer",
                "measure each declared Power level at the receiver"),2*lane.gaps().size());
    }
    private static Plan hopper(Request req) {
        Pos exit=Pos.dir(req.from().face());
        Pos travel=Pos.dir(req.to().face()).scale(-1);
        Cell sender=req.installed().get(req.from().pos());
        Cell receiver=req.installed().get(req.to().pos());
        if (sender==null || receiver==null || !sender.material() || !receiver.material()) {
            throw new IllegalArgumentException("Hopper transport needs inventory endpoints");
        }
        if (travel.equals(UP)) throw new IllegalArgumentException("Hoppers cannot push upward");
        if (!exit.equals(DOWN) && (!sender.block().equals("minecraft:hopper")
                || !facing(exit).equals(sender.state().get("facing")))) {
            throw new IllegalArgumentException("Extract below a container or use a directed output hopper");
        }
        Channel lane=channel(req,req.from().outside(),travel);
        if (lane.gaps().isEmpty() && !exit.equals(travel)) throw new IllegalArgumentException("Misaligned direct item transfer");
        var pieces=new ArrayList<Piece>();
        for (Pos p:lane.gaps()) pieces.add(Piece.block(p,"minecraft:hopper",Map.of("facing",facing(travel),"enabled","true")));
        if (pieces.isEmpty() && !sender.block().equals("minecraft:hopper") && !receiver.block().equals("minecraft:hopper")) {
            throw new IllegalArgumentException("Adjacent passive containers need a transfer device");
        }
        return new Plan("hopper",pieces,List.of("pullable inventory and compatible item slots",
                "hoppers unlocked and receiver has capacity","measure transfer rate and filtering"),null);
    }
    private static Plan passage(Request req) {
        Channel lane=aligned(req,true);
        String request=req.from().type().toLowerCase(Locale.ROOT);
        boolean rail=request.contains("minecart") || request.startsWith("rail")
                || req.using()!=null && req.using().toLowerCase(Locale.ROOT).startsWith("rail");
        var pieces=new ArrayList<Piece>();
        for (Pos p:lane.gaps()) {
            pieces.add(Piece.floor(p.add(DOWN)));
            pieces.add(rail ? Piece.block(p,"minecraft:rail",Map.of("shape",lane.axis().x()==0 ? "north_south" : "east_west",
                    "waterlogged","false")) : Piece.clearance(p));
            pieces.add(Piece.clearance(p.add(UP)));
        }
        return new Plan(rail ? "rail" : "passage",pieces,List.of("entity fits a one-wide two-high passage",
                rail ? "continuous endpoint rails and propulsion" : "entity movement and endpoint clearance"),null);
    }
    private static Plan water(Request req) {
        if (req.from().type().contains("<") && !req.from().type().toLowerCase(Locale.ROOT).contains("water")) {
            throw new IllegalArgumentException("The built-in flume transports water only");
        }
        Channel lane=aligned(req,true);
        Cell feeder=req.installed().get(req.from().pos());
        if (feeder==null || !feeder.block().equals("minecraft:water") || !"0".equals(feeder.state().getOrDefault("level","0"))) {
            throw new IllegalArgumentException("Water channel needs a source block at its inlet");
        }
        Pos side=lane.axis().cross(UP);
        var pieces=new ArrayList<Piece>();
        int level=0;
        for (Pos p:lane.gaps()) {
            if (++level>7) throw new IllegalArgumentException("Level water channel requires a drop or another source");
            pieces.add(Piece.floor(p.add(DOWN)));
            pieces.add(Piece.floor(p.add(side)));
            pieces.add(Piece.floor(p.sub(side)));
            pieces.add(Piece.block(p,"minecraft:water",Map.of("level",Integer.toString(level))));
        }
        return new Plan("water-channel",pieces,List.of("water persists in this dimension",
                "measure fluid updates, inlet containment and outlet flow"),null);
    }
    private static Plan push(Request req) {
        Channel lane=aligned(req,false);
        Cell actuator=req.installed().get(req.from().pos());
        if (actuator==null || !Set.of("minecraft:piston","minecraft:sticky_piston").contains(actuator.block())
                || !facing(lane.axis()).equals(actuator.state().get("facing"))) {
            throw new IllegalArgumentException("Mechanical path needs an aligned piston");
        }
        Cell load=req.installed().get(req.to().pos());
        if(load==null || !load.material())throw new IllegalArgumentException("Push connection needs a physical load at "+req.to().pos().key());
        List<Piece> pieces=new ArrayList<>();
        for (Pos p:lane.gaps()) pieces.add(Piece.block(p,"minecraft:stone",Map.of()));
        pieces.add(Piece.clearance(req.to().pos().add(lane.axis())));
        return new Plan("piston-push",pieces,List.of("one-block stroke","measure push limit, payload mobility and actuation"),null);
    }
    private static Plan space(Request req) {
        Channel lane=aligned(req,false);
        return new Plan("aligned-space",lane.gaps().stream().map(Piece::clearance).toList(),List.of(),0);
    }
}
