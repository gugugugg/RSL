package dev.rsl.core;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Immutable binding of a physical candidate to one frozen trial site. No project lookup. */
public final class Installation {
    public record Placement(String partId,String dimension,Pos anchor,Pos target,Pos offset,Pos min,Pos max) {}
    private final Map<String,Placement> parts;
    private Installation(Map<String,Placement> parts) { this.parts=Collections.unmodifiableMap(parts); }

    public static Installation of(Blueprint bp,Scenario plan) {
        var parts=new LinkedHashMap<String,Placement>();
        var deployed=bp.metadata().get("deploymentSnapshot");
        if (deployed!=null && (plan.dependencies()==null || !deployed.equals(plan.dependencies().get("deploymentSnapshot"))))
            throw new IllegalArgumentException("DEPLOYMENT_CONDITIONS_CHANGED 请沿用此部署视图冻结的试验");
        var dimensions=plan.conditions().getAsJsonObject("dimensions");
        for (var part:bp.parts()) {
            String id=part.id();
            String dimension=dimensions!=null && dimensions.has(id)?dimensions.get(id).getAsString():part.dimension();
            var target=plan.mount(id);
            if (deployed!=null && (!target.equals(part.anchor()) || !dimension.equals(part.dimension())))
                throw new IllegalArgumentException("DEPLOYMENT_MOVED "+id);
            var offset=target.sub(part.anchor());
            var placement=new Placement(id,dimension,part.anchor(),target,offset,
                    part.min()==null?null:part.min().add(offset),part.max()==null?null:part.max().add(offset));
            if (parts.put(id,placement)!=null) throw new IllegalArgumentException("DUPLICATE_PART "+id);
        }
        return new Installation(parts);
    }
    public Placement placement(String partId) {
        var p=parts.get(partId);
        if (p==null) throw new IllegalArgumentException("UNKNOWN_PART "+partId);
        return p;
    }
    public String dimension(String partId) { return placement(partId).dimension(); }
    public Pos offset(String partId) { return placement(partId).offset(); }
    public Pos world(String partId,Pos local) { return local.add(offset(partId)); }
    public Map<String,Placement> parts() { return parts; }

    public static boolean electricalInput(Blueprint.Port port) {
        if (port.readonly() || !Set.of("input","inout").contains(port.direction())) return false;
        String type=port.type().split("<",2)[0];
        return Set.of("Signal","Clock","Pulse","Bus","Bool","Power").contains(type);
    }

    /** Check only the removable drivers at this trial's mount, including cross-part collisions. */
    public Optional<JsonObject> fixtureConflict(Blueprint bp) {
        record Site(String dimension,Pos world) {}
        var drivers=new HashMap<Site,Blueprint.Port>();
        for (var port:bp.ports()) if (electricalInput(port)) {
            var site=new Site(dimension(port.part()),world(port.part(),port.outside()));
            var other=drivers.putIfAbsent(site,port);
            if (other!=null) return Optional.of(obj("status","FAIL","code","FIXTURE_OVERLAP","port",port.name(),
                    "partId",port.part(),"dimension",site.dimension(),"world",site.world(),
                    "otherPort",other.name(),"otherPart",other.part()));
        }
        if (!drivers.isEmpty()) for (var cell:bp.cells()) {
            var site=new Site(dimension(cell.part()),world(cell.part(),cell.pos()));
            var port=drivers.get(site);
            if (port!=null) return Optional.of(obj("status","FAIL","code","FIXTURE_OVERLAP","port",port.name(),
                    "partId",port.part(),"dimension",site.dimension(),"world",site.world(),
                    "otherPart",cell.part(),"owner",cell.owner(),"block",cell.block(),"machinePos",cell.pos()));
        }
        return Optional.empty();
    }

    /** The removable drivers never enter placement inventory or construction. */
    public JsonObject describe(Blueprint bp,Scenario plan) {
        var ports=new JsonArray();
        var fixtures=new JsonArray();
        for (var p:bp.ports()) {
            ports.add(obj("port",p,"world",world(p.part(),p.pos()),"dimension",dimension(p.part())));
            if (electricalInput(p))
                fixtures.add(obj("port",p.name(),"partId",p.part(),"world",world(p.part(),p.outside()),
                        "dimension",dimension(p.part()),"type",p.type()));
        }
        var binding=obj("candidateId",bp.candidateId(),"profileId",bp.profileId(),"specId",plan.specId(),"planId",plan.planId(),
                "parts",parts,"ports",ports,"fixtures",fixtures,"environment",plan.environment(),
                "inputPolicy",plan.dependencies().get("inputPolicy"),"trials",plan.trials().stream()
                        .map(t->obj("id",t.id(),"warmup",t.warmup(),"duration",t.duration(),"actions",t.actions())).toList());
        if(bp.metadata().has("deploymentSnapshot")) binding.add("deploymentSnapshot",bp.metadata().get("deploymentSnapshot"));
        return binding;
    }
}
