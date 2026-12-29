package dev.rsl.compiler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.lang.Ast;
import dev.rsl.lang.SyntaxError;
import dev.rsl.logic.LogicModel;
import dev.rsl.logic.Synthesizer;
import java.util.*;

import static dev.rsl.compiler.Sources.child;

/** Directed, lane-level dependencies of the specification, independent of chosen block layouts. */
final class FeedbackGraph {
    private enum Kind { LOGIC, CONTACT, TRANSFER, UNKNOWN }
    private record Edge(String from,String to,Kind kind,Ast.Span site) {}
    private final Map<String,List<Edge>> next=new LinkedHashMap<>();
    private final List<Edge> equations=new ArrayList<>();
    private final Map<String,List<JsonObject>> contracts=new LinkedHashMap<>();

    static JsonArray verify(Expansion.Frame root,JsonArray requirements,
                            Map<Expansion.Frame,Synthesizer.Prepared> specifications) {
        var graph=new FeedbackGraph();
        for(var item:requirements) {
            var check=item.getAsJsonObject();
            if("transfer".equals(check.get("operation").getAsString()))
                graph.contracts.computeIfAbsent(check.get("path").getAsString(),k->new ArrayList<>())
                        .add(check.getAsJsonObject("protocol"));
        }
        graph.visit(root,specifications);
        graph.check();
        var result=new JsonArray();
        for(var list:graph.next.values())for(var edge:list)
            result.add(Json.obj("from",edge.from,"to",edge.to,"kind",edge.kind,"source",edge.site));
        return result;
    }

    static void verifySelection(JsonArray base,JsonArray added) {
        if(base==null || added==null || added.isEmpty())return;
        var graph=new FeedbackGraph();
        for(var rows:List.of(base,added))for(var item:rows) {
            var row=item.getAsJsonObject();
            graph.add(row.get("from").getAsString(),row.get("to").getAsString(),
                    Kind.valueOf(row.get("kind").getAsString()),Json.GSON.fromJson(row.get("source"),Ast.Span.class));
        }
        graph.check();
    }

    private void add(String from,String to,Kind kind,Ast.Span site) {
        var edge=new Edge(from,to,kind,site);
        next.computeIfAbsent(from,k->new ArrayList<>()).add(edge);
        if(kind==Kind.LOGIC)equations.add(edge);
    }

    private void visit(Expansion.Frame f,Map<Expansion.Frame,Synthesizer.Prepared> specifications) {
        for(var body:f.pieces.values())visit(body.frame(),specifications);
        for(var entry:f.expose.entrySet()) {
            String external=child(f.path,entry.getKey()), internal=child(f.path,entry.getValue().source());
            var port=f.ports.get(entry.getKey());
            var site=entry.getValue().declaration().span();
            if(!port.direction().equals("output"))add(external,internal,Kind.CONTACT,site);
            if(!port.direction().equals("input"))add(internal,external,Kind.CONTACT,site);
        }
        for(var link:f.edges) {
            String from=child(f.path,link.get("from").getAsString()),to=child(f.path,link.get("to").getAsString());
            add(from,to,Kind.CONTACT,Json.GSON.fromJson(link.get("source"),Ast.Span.class));
        }
        var specification=specifications.getOrDefault(f,f.program);
        if(specification!=null) {
            for(var output:specification.outputs())
                for(var input:LogicModel.dependencies(specification,output.id()))
                    add(child(f.path,input),child(f.path,output.name()),Kind.LOGIC,output.source());
            return;
        }
        var declared=contracts.getOrDefault(f.path,List.of());
        var covered=new HashSet<List<String>>();
        for(var protocol:declared) {
            var inputs=protocol.getAsJsonArray("sources");
            var outputs=protocol.getAsJsonArray("destinations");
            for(int i=0;i<inputs.size();i++) {
                String from=inputs.get(i).getAsString(),to=outputs.get(i).getAsString();
                for(var lane:outputs)covered.add(List.of(from,lane.getAsString()));
                if(!"sampled".equals(protocol.get("path").getAsString()))add(from,to,Kind.TRANSFER,f.decl.span());
            }
        }
        // A hand-built segment gives no permission to break a feedback loop through synthesized equations.
        // Purely manual circuits have no equation in this graph and remain available for physical testing.
        for(var output:f.ports.values())if(!output.direction().equals("input") && !f.expose.containsKey(output.name()))
            for(var input:f.ports.values())if(!input.direction().equals("output") && !f.expose.containsKey(input.name())) {
                String from=child(f.path,input.name()),to=child(f.path,output.name());
                if(!covered.contains(List.of(from,to)))add(from,to,Kind.UNKNOWN,f.decl.span());
            }
    }

    private void check() {
        for(var origin:equations) {
            var back=new LinkedHashMap<String,Edge>();
            var queue=new ArrayDeque<String>();
            queue.add(origin.to);
            back.put(origin.to,origin);
            while(!queue.isEmpty()) {
                String current=queue.remove();
                if(current.equals(origin.from)) {
                    var cycle=new LinkedList<String>();
                    boolean missing=false;
                    while(!current.equals(origin.to)) {
                        cycle.addFirst(current);
                        var edge=back.get(current);
                        missing|=edge.kind==Kind.UNKNOWN;
                        current=edge.from;
                    }
                    cycle.addFirst(origin.to);
                    cycle.addFirst(origin.from);
                    String code=missing?"LOGIC_DEPENDENCY_UNKNOWN 缺少组合依赖或采样状态契约":"LOGIC_CYCLE 组合环";
                    throw new SyntaxError(origin.site,code+" "+String.join(" -> ",cycle));
                }
                for(var edge:next.getOrDefault(current,List.of()))
                    if(back.putIfAbsent(edge.to,edge)==null)queue.add(edge.to);
            }
        }
    }
}
