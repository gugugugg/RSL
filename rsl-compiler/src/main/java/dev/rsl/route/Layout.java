package dev.rsl.route;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.Source;
import dev.rsl.core.Pos;
import dev.rsl.profile.TargetProfile;
import dev.rsl.space.Transform;
import java.util.*;

/** Single-part layout IR. Names such as left.dst refer to ports on the untransformed fragment. */
public final class Layout {
    public enum Status { STATIC_OK, CANCELLED, BUDGET_EXHAUSTED, SEARCH_STALLED, NO_SOLUTION }
    public record Result(Status status, Blueprint blueprint, String detail,
                         List<Blueprint> alternatives, WorkBudget.Progress work, List<String> diagnostics) {}
    public record Review(boolean valid, String detail, JsonObject physical, List<String> unknown) {}
    public record Timing(int earliestGt, int latestGt, int pulseGt, int minimumPower,
                         int maxSkewGt, int maxFanout) {
        public static final Timing OPEN = new Timing(0,Integer.MAX_VALUE,Integer.MAX_VALUE,1,Integer.MAX_VALUE,Integer.MAX_VALUE);
        public Timing(int earliestGt, int latestGt) { this(earliestGt,latestGt,Integer.MAX_VALUE,1,Integer.MAX_VALUE,Integer.MAX_VALUE); }
    }
    public record Region(Pos min, Pos max) {
        public Region {
            if (min.x()>max.x() || min.y()>max.y() || min.z()>max.z()) throw new IllegalArgumentException("Empty box " + min + ".." + max);
        }
        boolean contains(Pos p) {
            return p.x()>=min.x() && p.x()<=max.x() && p.y()>=min.y() && p.y()<=max.y() && p.z()>=min.z() && p.z()<=max.z();
        }
        Region plus(Pos p) { return new Region(low(min,p),high(max,p)); }
        Region plus(Region other) { return plus(other.min).plus(other.max); }
        long volume() { return (1L+max.x()-min.x())*(1L+max.y()-min.y())*(1L+max.z()-min.z()); }
        static Pos low(Pos a, Pos b) { return new Pos(Math.min(a.x(),b.x()),Math.min(a.y(),b.y()),Math.min(a.z(),b.z())); }
        static Pos high(Pos a, Pos b) { return new Pos(Math.max(a.x(),b.x()),Math.max(a.y(),b.y()),Math.max(a.z(),b.z())); }
        static Region of(Pos a, Pos b) { return new Region(low(a,b),high(a,b)); }
    }
    public record Site(String id, Map<String,Boolean> facts, Set<Pos> occupied,Pos anchor) {
        public Site(String id,Map<String,Boolean> facts,Set<Pos> occupied) { this(id,facts,occupied,null); }
        public Site { facts=Map.copyOf(facts); occupied=Set.copyOf(occupied); }
        public Set<Pos> local(Pos machineAnchor) {
            if(anchor==null)return occupied;
            Set<Pos> cells=new HashSet<>();
            var offset=machineAnchor.sub(anchor);
            for(Pos world:occupied)cells.add(world.add(offset));
            return cells;
        }
    }
    public enum Failure { CROSSTALK, LATE }
    public record Feedback(String candidateId, String specId, String runId, String network, int gt,
                           Failure failure, Pos observed, Pos interference, int lateByGt,
                           boolean driverVerified, boolean environmentVerified) {}
    private record Observation(Blueprint parent,Feedback cause,Set<String> authorized) {}
    private Observation observation;

    public Layout measured(Blueprint parent,Feedback cause,Set<String> authorized) {
        observation=new Observation(parent,cause,Set.copyOf(authorized));
        specId=cause.specId();
        return this;
    }
    enum Order { PRIORITY, WEIGHTED, PARETO }
    record Reserved(Region box, String reason) {}
    record Link(String from, String to, Source source, Timing timing) {}
    record Latency(String from, String to, int limitGt) {}
    record Dock(String fixed, String moving) {}
    record Pose(Pos at, int yaw, int implementation) {}
    static final class Instance {
        final String id;
        final List<Blueprint> choices = new ArrayList<>();
        final Pos at;
        final Region anchors;
        Region inside;
        dev.rsl.space.Region exactInside,exactAnchors;
        List<Integer> turns=List.of(0);
        Transform basis=Transform.IDENTITY;
        String relative;
        Pos offset;
        Dock dock;
        Instance(String id, Blueprint fragment, Pos at, Region anchors) {
            this.id=id;
            this.at=at;
            this.anchors=anchors;
            choices.add(fragment);
        }
    }

    final String name, designId, profileId;
    final Map<String,Instance> instances=new LinkedHashMap<>();
    final List<Link> links=new ArrayList<>();
    final Connectors.Registry connectors=Connectors.standard();
    final Map<String,String> using=new LinkedHashMap<>();
    final List<Reserved> reserved=new ArrayList<>();
    final List<Blueprint.Cell> fixedCells=new ArrayList<>();
    final List<JsonObject> fixedEntities=new ArrayList<>(),fixedTiles=new ArrayList<>();
    final Set<dev.rsl.space.SpatialRules.ExternalSupport> supportFixtures=new HashSet<>();
    @FunctionalInterface
    public interface CellOrientation {
        Map<String,String> resolve(String instance,Blueprint.Cell cell,Transform placement);
    }
    CellOrientation cellOrientation;
    /** Agreements between two named fragments must hold at their candidate poses.
     * A replacement occupies the grid only once, on behalf of the surviving owner. */
    public interface CellClaims {
        boolean omitted(String instance,Pos local);
        void check(Map<String,Transform> poses);
        boolean shareRegion(String first,String second,Pos at,Map<String,Transform> poses);
    }
    CellClaims claims;
    public Layout cellClaims(CellClaims claims) { this.claims=claims;return this; }
    boolean nestedAssembly;
    boolean partialLayout;
    boolean allPlacements;
    private boolean outerPreference;
    public void assemblyScope(boolean partial,boolean outer) {
        partialLayout=partial;
        outerPreference=outer;
        allPlacements=outer;
    }
    public boolean partialLayout() { return partialLayout; }
    public boolean outerPreference() { return outerPreference; }
    public boolean stoppedAtFirst() {
        return partialLayout && !allPlacements && objectives.isEmpty()
                && instances.values().stream().anyMatch(i->i.turns.size()>1 || i.choices.size()>1 ||
                i.anchors==null || i.anchors.volume()>1);
    }
    public void remainingPlacements() { allPlacements=true; }
    final List<Latency> latencies=new ArrayList<>();
    final Map<String,String> exposed=new LinkedHashMap<>();
    final Map<String,Boolean> requirements=new LinkedHashMap<>();
    final List<Site> sites=new ArrayList<>();
    final Map<String,Double> objectives=new LinkedHashMap<>();
    final Map<String,Double> scales=new LinkedHashMap<>();
    final Set<String> maximize=new LinkedHashSet<>();
    record Goal(String name,String metric,String aggregate,double factor) {}
    record Group(Order mode,List<Goal> terms) {
        /** -1 for better, +1 for worse, 0 for equal and 2 for an incomparable tradeoff. */
        int compare(Map<String,Double> a,Map<String,Double> b) {
            double left=0,right=0;
            int decision=0;
            for(var term:terms) {
                double x=a.get(term.name)*term.factor, y=b.get(term.name)*term.factor;
                if(mode==Order.WEIGHTED) { left+=x; right+=y; continue; }
                int sign=Double.compare(x,y);
                if(sign!=0 && mode==Order.PRIORITY)return sign;
                if(sign!=0 && decision!=0 && decision!=sign)return 2;
                if(sign!=0)decision=sign;
            }
            return mode==Order.WEIGHTED?Double.compare(left,right):decision;
        }
    }
    final List<Group> preferences=new ArrayList<>();
    public boolean paretoPreference() {
        return order==Order.PARETO || preferences.stream().anyMatch(group->group.mode()==Order.PARETO);
    }
    public Layout preference(JsonObject group) {
        var mode=Order.valueOf(group.get("kind").getAsString().toUpperCase(Locale.ROOT));
        var terms=new ArrayList<Goal>();
        for(var item:group.getAsJsonArray("terms")) {
            var term=item.getAsJsonObject();
            String metric=term.get("objective").getAsString();
            String aggregate=term.has("aggregate")?term.get("aggregate").getAsString():"";
            String name=aggregate.isEmpty()?metric:aggregate+"("+metric+")";
            double factor=1;
            if(mode==Order.WEIGHTED) {
                double weight=term.get("weight").getAsDouble(), scale=term.get("scale").getAsDouble();
                if(!Double.isFinite(weight) || weight<0 || !Double.isFinite(scale) || scale<=0)
                    throw new IllegalArgumentException("OBJECTIVE_SCALE "+name);
                if(weight==0)continue;
                factor=weight/scale;
                scales.put(name,scale);
            }
            if("maximize".equals(term.get("direction").getAsString())) { factor=-factor; maximize.add(name); }
            terms.add(new Goal(name,metric,aggregate,factor));
            objectives.put(name,term.get("weight").getAsDouble());
        }
        if(terms.isEmpty())throw new IllegalArgumentException("OBJECTIVE_WEIGHT empty objective group");
        if(preferences.isEmpty())order=mode;
        preferences.add(new Group(mode,List.copyOf(terms)));
        return this;
    }
    Region bounds;
    Order order=Order.PRIORITY;
    String specId;
    TargetProfile profile;
    Blueprint incrementalFrom;
    String metricScope="";
    final List<JsonObject> hardMetrics=new ArrayList<>();
    public Layout hardMetrics(String instance,String part,com.google.gson.JsonArray obligations) {
        metricScope=instance;
        if(obligations!=null)for(var item:obligations) {
            var row=item.getAsJsonObject();
            if(row.has("measurements") && row.has("path") && instance.equals(row.get("path").getAsString())
                    && part.equals(row.get("part").getAsString()))hardMetrics.add(row);
        }
        return this;
    }
    public Layout reuseRoutes(Blueprint previous) {
        if(previous.profileId().equals(profileId))incrementalFrom=previous;
        return this;
    }

    public Layout(String name, String designId, String profileId) {
        this.name=name;
        this.designId=designId;
        this.profileId=profileId;
    }
    private Layout add(String id, Blueprint bp, Pos at, Region anchors) {
        if (instances.putIfAbsent(id,new Instance(id,bp,at,anchors))!=null) throw new IllegalArgumentException("Duplicate instance " + id);
        return this;
    }
    static String owner(String port) {
        int split=port.lastIndexOf('.');
        if (split<1) throw new IllegalArgumentException("Expected instance.port, got " + port);
        return port.substring(0,split);
    }
    static String local(String port) { return port.substring(port.lastIndexOf('.')+1); }
    Instance instance(String id) {
        Instance i=instances.get(id);
        if (i==null) throw new IllegalArgumentException("Unknown instance " + id);
        return i;
    }
    public Layout fixed(String owner, Blueprint fragment, Pos at) { return add(owner,fragment,at,new Region(at,at)); }
    public Layout flexible(String owner, Blueprint fragment, Pos at, Pos min, Pos max) {
        return add(owner,fragment,at,new Region(min,max));
    }
    public Layout flexible(String owner,Blueprint fragment,Pos at,dev.rsl.space.Region domain) {
        flexible(owner,fragment,at,domain.min(),domain.max());
        instance(owner).exactAnchors=domain;
        return this;
    }
    public Layout auto(String owner, Blueprint fragment) { return add(owner,fragment,null,null).anyOrientation(owner); }
    public Layout fixedCells(Collection<Blueprint.Cell> cells) { fixedCells.addAll(cells); return this; }
    /** Initial objects written by the enclosing frame use the same coordinates as its fixed cells. */
    public Layout fixedContents(Collection<JsonObject> entities,Collection<JsonObject> blockEntities) {
        fixedEntities.addAll(entities);
        fixedTiles.addAll(blockEntities);
        return this;
    }
    /** The compiler keeps the original state and basis of any provisionally rotated subassembly. */
    public Layout assembledStates(boolean nested,CellOrientation resolve) {
        nestedAssembly=nested;
        cellOrientation=resolve;
        return this;
    }
    public Layout externalSupport(Pos installed,Pos outside) {
        supportFixtures.add(new dev.rsl.space.SpatialRules.ExternalSupport(Blueprint.MAIN,installed,outside));
        return this;
    }
    public Layout orientation(String owner, Transform placement) {
        instance(owner).basis=new Transform(placement.xAxis(),placement.yAxis(),placement.zAxis(),Pos.ZERO);
        instance(owner).turns=List.of(0);
        return this;
    }
    public Layout anyOrientation(String owner) {
        var instance=instance(owner);
        var values=new ArrayList<Integer>();
        values.add(0);
        for(int i=0;i<Transform.rotations().size();i++) {
            var pose=Transform.rotations().get(i);
            if(!pose.equals(Transform.IDENTITY))values.add(-1-i);
        }
        instance.turns=List.copyOf(values);
        return this;
    }
    /** Negative indices distinguish an orthogonal basis from a legacy horizontal turn in degrees. */
    public static int rotation(String up,String forward) {
        var basis=Transform.placement(Pos.ZERO,Pos.ZERO,up,forward,null);
        return -1-Transform.rotations().indexOf(basis);
    }
    public Layout implementation(String owner, Blueprint alternative) { instance(owner).choices.add(alternative); return this; }
    public Layout relative(String owner, String base, Pos offset) {
        Instance i=instance(owner); i.relative=base; i.offset=offset; return this;
    }
    public Layout rotations(String owner, int... degrees) {
        List<Integer> values=new ArrayList<>();
        for (int d : degrees) {
            if(d<0 && d>=-Transform.rotations().size()) { values.add(d); continue; }
            if (d%90!=0) throw new IllegalArgumentException("Horizontal block rotation must be a multiple of 90");
            values.add(Math.floorMod(d,360));
        }
        if(values.isEmpty())throw new IllegalArgumentException("Missing allowed rotation for "+owner);
        instance(owner).turns=values.stream().distinct().toList();
        return this;
    }
    public Layout dock(String from, String to) {
        align(from,to);
        if (links.stream().noneMatch(l->l.from.equals(from)&&l.to.equals(to))) connect(from,to,null);
        return this;
    }
    public Layout align(String fixedPort,String movingPort) {
        instance(owner(movingPort)).dock=new Dock(fixedPort,movingPort);
        return this;
    }
    public Layout inside(String owner, Pos min, Pos max) { instance(owner).inside=new Region(min,max); return this; }
    public Layout inside(String owner,dev.rsl.space.Region domain) {
        inside(owner,domain.min(),domain.max());
        instance(owner).exactInside=domain;
        return this;
    }
    public Layout bounds(Pos min, Pos max) { bounds=new Region(min,max); return this; }
    public Layout reserve(Pos min, Pos max) { reserved.add(new Reserved(new Region(min,max),"reserve")); return this; }
    public Layout sweep(Pos min, Pos max) { reserved.add(new Reserved(new Region(min,max),"mechanical sweep")); return this; }
    public Layout connect(String from, String to, Source source) { return connect(from,to,source,Timing.OPEN); }
    public Layout register(String typeOrName, Connectors.Connector implementation) {
        connectors.register(typeOrName,implementation);
        return this;
    }
    public Layout connectUsing(String from, String to, Source source, String connector) {
        return connectUsing(from,to,source,connector,Timing.OPEN);
    }
    public Layout connectUsing(String from, String to, Source source, String connector, Timing timing) {
        using.put(to,connector);
        return connect(from,to,source,timing);
    }
    public Layout connect(String from, String to, Source source, Timing timing) {
        if (source==null) source=new Source("<layout>",1,1,0,0,name,"connect",List.of(from,to));
        links.add(new Link(from,to,source,timing)); return this;
    }
    public Layout expose(String from, String alias) {
        if (exposed.putIfAbsent(alias,from)!=null) throw new IllegalArgumentException("Duplicate exposed port " + alias);
        return this;
    }
    public Layout requireLatency(String from, String to, int maxGt) { latencies.add(new Latency(from,to,maxGt)); return this; }
    public Layout site(String name, Map<String,Boolean> facts, Set<Pos> occupied) { sites.add(new Site(name,facts,occupied)); return this; }
    public Layout require(String fact, boolean value) { requirements.put(fact,value); return this; }
    public Layout spec(String frozenId) { specId=frozenId; return this; }
    public Layout profile(TargetProfile target) {
        if (!target.id().equals(profileId)) throw new IllegalArgumentException("Layout profile mismatch");
        profile=target; return this;
    }
    public Layout prefer(String... terms) {
        if (order!=Order.PRIORITY) objectives.clear();
        order=Order.PRIORITY;
        for (String term : terms) objectives.put(term,1.0);
        return this;
    }
    public Layout weighted(Map<String,Double> terms) {
        var unit=new LinkedHashMap<String,Double>();
        terms.keySet().forEach(k->unit.put(k,1.0));
        return weighted(terms,unit);
    }
    public Layout weighted(Map<String,Double> terms, Map<String,Double> reference) {
        boolean positive=false;
        for(var term:terms.entrySet()) {
            double weight=term.getValue();
            double scale=reference.getOrDefault(term.getKey(),Double.NaN);
            if(!Double.isFinite(weight) || weight<0)throw new IllegalArgumentException("OBJECTIVE_WEIGHT "+term.getKey());
            if(!Double.isFinite(scale) || scale<=0)throw new IllegalArgumentException("OBJECTIVE_SCALE "+term.getKey());
            positive|=weight>0;
        }
        if(!positive)throw new IllegalArgumentException("OBJECTIVE_WEIGHT empty objective group");
        order=Order.WEIGHTED; objectives.clear(); objectives.putAll(terms); scales.clear(); scales.putAll(reference); return this;
    }
    public Layout maximize(String term) { maximize.add(term); return this; }
    public Layout pareto(String... terms) { objectives.clear(); prefer(terms); order=Order.PARETO; return this; }
    public Result solve(WorkBudget work) {
        if(observation!=null)return repair(observation.parent(),observation.cause(),observation.authorized(),work);
        return new PlacementSearch(this,work,null,null).solve();
    }
    public static Review recheck(Blueprint candidate) {
        try {
            var manual=PhysicalNetworks.inspect(candidate.cells(),candidate.metadata(),WorkBudget.current());
            if(candidate.metadata().has("crossbar"))return RouteBlueprint.recheck(candidate);
            if(!candidate.metadata().has("layout") && !manual.getAsJsonArray("manualWires").isEmpty())
                return new Review(true,"manual networks reconstructed from final cells",manual,List.of());
            var review=SignalAudit.recheck(candidate);
            if(!manual.getAsJsonArray("manualWires").isEmpty())review.physical().add("manualWires",manual.get("manualWires"));
            return review;
        } catch (PlacementSearch.Conflict | IllegalArgumentException failure) {
            return new Review(false,failure.getMessage(),new JsonObject(),List.of());
        }
    }
    public Result repair(Blueprint parent, Feedback observation, Set<String> authorizedNetworks, WorkBudget work) {
        Objects.requireNonNull(parent);
        if (!authorizedNetworks.contains(observation.network()) || !parent.candidateId().equals(observation.candidateId())
                || !parent.designId().equals(designId) || !parent.profileId().equals(profileId)
                || !Objects.equals(observation.specId(),specId) || specId==null || observation.runId().isBlank()
                || !observation.driverVerified() || !observation.environmentVerified()) {
            throw new IllegalArgumentException("Feedback must match a verified authorized candidate, specification and run");
        }
        var local=new PlacementSearch(this,work,parent,observation).solve();
        if(local.status()!=Status.SEARCH_STALLED || authorizedNetworks.size()==1)return local;
        // An unchanged neighboring tree can obstruct the detour. Retry within the same authorization.
        Set<String> expansion=new LinkedHashSet<>();
        for(Link link:links)if(authorizedNetworks.contains(link.from()))expansion.add(link.from());
        if(expansion.size()<2)return local;
        return new PlacementSearch(this,work,parent,observation,expansion).solve();
    }
}
