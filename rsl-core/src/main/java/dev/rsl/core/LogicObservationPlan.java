package dev.rsl.core;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Logical subscriptions are part of the frozen test. Physical coverage is recorded separately per execution. */
public final class LogicObservationPlan {
    private LogicObservationPlan() {}
    public static final String KEY="logicObservationPlan";
    public static final String RECEIPT="logicObservation";
    private static final String FORMAT="rsl.logicObservation/1";

    private static JsonArray array(JsonObject row,String key) {
        return row!=null&&row.has(key)&&row.get(key).isJsonArray()?row.getAsJsonArray(key):new JsonArray();
    }
    private static void add(Set<String> names,JsonObject row,String key) {
        if(row.has(key)&&row.get(key).isJsonPrimitive())names.add(row.get(key).getAsString());
        else for(var item:array(row,key))if(item.isJsonPrimitive())names.add(item.getAsString());
    }
    private static void reads(JsonElement e,Set<String> names) {
        if(e==null)return;
        if(e.isJsonArray())for(var item:e.getAsJsonArray())reads(item,names);
        else if(e.isJsonObject()) {
            var o=e.getAsJsonObject();
            add(names,o,"port");
            for(var field:o.entrySet())if(!field.getKey().equals("source"))reads(field.getValue(),names);
        }
    }
    private static String stage(Blueprint.Source source,int gt) {
        return source==null?(gt<0?"setup":"timeline"):source.reason();
    }
    private static JsonObject channel(String source,Set<String> pins,Set<String> available) {
        var missing=new TreeSet<>(pins);
        missing.removeAll(available);
        return obj("source",source,"pins",pins,"missing",missing,
                "status",pins.isEmpty()?"NOT_REQUESTED":missing.isEmpty()?"AVAILABLE":
                        missing.size()==pins.size()?"UNAVAILABLE":"PARTIAL");
    }
    private static Set<String> contacts(Blueprint bp) {
        var ports=new TreeSet<String>();
        for(var e:array(bp.metadata().getAsJsonObject("traceData"),"ports")) {
            var row=e.getAsJsonObject();
            if(row.has("part")&&row.has("pos"))add(ports,row,"name");
        }
        return ports;
    }
    /** The contract keeps logical paths, not location-dependent wiring from one candidate. */
    public static Scenario freeze(Scenario spec,Blueprint bp) {
        if(bp==null||!Semantics.isV4(Semantics.revision(spec.dependencies()))||
                array(bp.metadata(),"logicContracts").isEmpty())return spec;
        var policy=spec.dependencies().getAsJsonObject("inputPolicy");
        var inputs=new TreeSet<String>();
        var clocks=new TreeSet<String>();
        var receivers=new TreeSet<String>();
        var requests=new TreeSet<String>();
        var responses=new TreeSet<String>();
        var outputs=new TreeSet<String>();
        var checkpoints=new TreeSet<String>();
        var drivers=new TreeSet<String>();
        var publicPins=new TreeSet<String>();
        var groups=new TreeMap<String,Set<String>>();
        for(var p:bp.ports()) {
            publicPins.add(p.name());
            if(Installation.electricalInput(p))drivers.add(p.name());
            if(p.lane()!=null&&p.name().endsWith("["+p.lane()+"]"))
                groups.computeIfAbsent(p.name().substring(0,p.name().lastIndexOf('[')),k->new TreeSet<>()).add(p.name());
        }
        for(var e:array(spec.dependencies(),"obligations")) {
            var ob=e.getAsJsonObject();
            if(new JsonPrimitive("timing").equals(ob.get("operation"))) {
                add(clocks,ob,"clock");
                add(inputs,ob,"inputs");
                add(receivers,ob,"inputs");
                add(receivers,ob,"clock");
                add(outputs,ob,"outputs");
            } else if(ob.has("sourcePath")&&ob.has("destinationPath")) {
                if(new JsonPrimitive("latency").equals(ob.get("operation")))add(responses,ob,"destinationPath");
                add(receivers,ob,"destinationPath");
            }
            for(var value:array(ob,"measurements")) {
                var m=value.getAsJsonObject();
                if(!new JsonPrimitive("latency").equals(m.get("kind")))continue;
                add(responses,m,"destinationPath");
                add(receivers,m,"destinationPath");
            }
        }
        for(var e:array(bp.metadata(),"logicContracts")) {
            var model=e.getAsJsonObject();
            if(model.has("instance")&&!model.get("instance").getAsString().isEmpty())continue;
            add(inputs,model,"inputs");
            add(outputs,model,"outputs");
            add(clocks,model,"clock");
        }
        var trials=new JsonArray();
        for(var trial:spec.trials()) {
            var actions=new JsonArray();
            var checks=new JsonArray();
            for(int i=0;i<trial.actions().size();i++) {
                var a=trial.actions().get(i);
                if(!"drive".equals(a.kind()))continue;
                requests.add(a.port());
                actions.add(obj("actionIndex",i,"requestedGt",a.gt(),"stage",stage(a.source(),a.gt()),"port",a.port()));
            }
            for(int i=0;i<trial.checks().size();i++) {
                var check=trial.checks().get(i);
                var names=new TreeSet<String>();
                reads(check.expression(),names);
                var pins=new TreeSet<String>();
                for(String name:names)pins.addAll(groups.getOrDefault(name,Set.of(name)));
                checkpoints.addAll(pins);
                checks.add(obj("planCheckIndex",i,"requestedGt",check.gt(),"stage",stage(check.source(),check.gt()),
                        "mode",check.mode(),"windowGt",check.window(),"pins",pins));
            }
            trials.add(obj("trial",trial.id(),"actions",actions,"checks",checks));
        }
        var taps=contacts(bp);
        var signals=new TreeSet<>(taps);
        signals.addAll(publicPins);
        var channels=obj("logicalInputs",channel("samples.values + samples.contacts",inputs,signals),
                "clockEdges",channel("events.power",clocks,signals),
                "driveReceipts",channel("events.drive + driveReadbacks",requests,drivers),
                "receivers",channel("samples.contacts",receivers,taps),
                "contractOutputs",channel("samples.values + samples.contacts",outputs,signals),
                "responseEdges",channel("events.power",responses,signals),
                "outputCheckpoints",channel("samples.values",checkpoints,publicPins));
        var plan=obj("format",FORMAT,"test",spec.name(),"target",spec.target(),
                "semanticRevision",Semantics.revision(spec.dependencies()),
                "inputPolicyId",Scenario.identity("input-policy",policy),"sampling",policy.get("sampling"),
                "order",List.of("actionIndex","actionSeq","seq"),"subscriptions",channels,"trials",trials);
        plan.addProperty("id",Scenario.identity("logic-observation",plan));
        var deps=spec.dependencies().deepCopy();
        deps.add(KEY,plan);
        return spec.withDependencies(deps);
    }
    /** Capture loaded terminal names, not predicted values. Samples and events remain the evidence of arrival. */
    public static JsonObject subscribe(Scenario spec,String trial,Set<String> ports,Set<String> contacts,Set<String> drivers) {
        var plan=spec.dependencies().getAsJsonObject(KEY);
        if(plan==null)return null;
        var scope=new JsonObject();
        var signals=new TreeSet<>(ports);
        signals.addAll(contacts);
        for(var e:plan.getAsJsonObject("subscriptions").entrySet()) {
            var requested=e.getValue().getAsJsonObject();
            var available=switch(e.getKey()) {
                case "driveReceipts" -> drivers;
                case "outputCheckpoints" -> ports;
                case "receivers" -> contacts;
                default -> signals;
            };
            var pins=new TreeSet<String>();
            add(pins,requested,"pins");
            scope.add(e.getKey(),channel(requested.get("source").getAsString(),pins,available));
        }
        return obj("format",FORMAT,"planId",plan.get("id"),"trial",trial,"subscriptions",scope);
    }
    public static JsonObject expected(Scenario spec,Blueprint bp,String trial) {
        var pins=new TreeSet<String>();
        var drivers=new TreeSet<String>();
        for(var port:bp.ports()) {
            pins.add(port.name());
            if(Installation.electricalInput(port))drivers.add(port.name());
        }
        return subscribe(spec,trial,pins,contacts(bp),drivers);
    }
}
