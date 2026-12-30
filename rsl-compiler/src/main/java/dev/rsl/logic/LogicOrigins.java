package dev.rsl.logic;

import dev.rsl.core.Json;
import dev.rsl.lang.Ast;
import dev.rsl.lang.Eval;
import dev.rsl.lang.Values;

import java.util.*;

/** Candidate-local graph edges and declarations. Physical stages refer to node and pin names. */
public record LogicOrigins(int version, List<Symbol> symbols, List<Gate> gates, List<Register> registers,
                           String clock) {
    public record Index(String variable,int ordinal,String value) {}
    public record Symbol(String name,String kind,String type,Ast.Span source,List<Index> indices,List<Word> words) {}
    public record Word(Integer word,List<Integer> nodes,List<String> pins,String folded,Integer width) {}
    public record Gate(String name,String kind,int a,int b,int sourceStart) {}
    public record Register(int read,int next,int inhibit,Ast.Span update) {}

    /** Expansion-only handles, before generated scopes disappear. */
    record Binding(Ast.Binding declaration,String wire,List<Index> indices,Object constant) {}

    static String display(Object value) {
        if(value instanceof Values.Bits bits)return bits.value().toString();
        if(value instanceof Boolean || value instanceof Number || value instanceof String)return value.toString();
        return null;
    }

    private static Word constant(Integer word,Object value) {
        int width=value instanceof Values.Bits bits?bits.width():value instanceof Boolean?1:0;
        return new Word(word,List.of(),null,display(value),width);
    }

    private static List<Word> constants(Object value) {
        if(value instanceof List<?> rows && !rows.isEmpty() && rows.getFirst() instanceof Values.Bits
                && Eval.base(Eval.typeOf(value)).equals("Array")) {
            var words=new ArrayList<Word>();
            for(int i=0;i<rows.size();i++)words.add(constant(i,rows.get(i)));
            return List.copyOf(words);
        }
        return List.of(constant(null,value));
    }

    static List<Symbol> capture(Ast.Decl decl,LogicExpansion expansion,LogicGraph graph) {
        var names=new ArrayList<Symbol>();
        var sinks=new HashMap<String,Integer>();
        for(var out:graph.outputs)sinks.put(out.name(),out.id());
        for(var port:graph.ports.values()) {
            var type=PortContracts.type(port.type(),graph.params);
            var pins=new ArrayList<String>();
            for(int bit=0;bit<type.width();bit++)pins.add(type.label(port.name(),bit));
            var ids=port.direction().equals("input")?graph.resolvedWords(port.name()).getFirst().bits():
                    pins.stream().map(sinks::get).toList();
            var word=new Word(null,ids,List.copyOf(pins),null,null);
            names.add(new Symbol(port.name(),port.direction(),port.type(),port.span(),List.of(),List.of(word)));
        }
        for(var entry:expansion.declarations) {
            var b=entry.declaration();
            if(entry.wire()==null) {
                names.add(new Symbol(b.name(),b.kind(),Eval.typeOf(entry.constant()),b.span(),
                        entry.indices(),constants(entry.constant())));
                continue;
            }
            var values=graph.resolvedWords(entry.wire());
            boolean array=b.type()!=null && Eval.base(b.type()).equals("Array");
            var words=new ArrayList<Word>();
            for(int i=0;i<values.size();i++)
                words.add(new Word(array?i:null,values.get(i).bits(),null,null,null));
            String type=values.getFirst().type().toString();
            if(array)type="Array<"+type+", "+values.size()+">";
            names.add(new Symbol(b.name(),b.kind(),type,b.span(),entry.indices(),List.copyOf(words)));
        }
        for(var param:decl.params()) {
            Object value=graph.params.get(param.name());
            if(value instanceof Values.Bits || value instanceof Boolean ||
                    value instanceof List<?> rows && !rows.isEmpty() && rows.getFirst() instanceof Values.Bits)
                names.add(new Symbol(param.name(),"parameter",Eval.typeOf(value),param.span(),List.of(),constants(value)));
        }
        return List.copyOf(names);
    }

    static Synthesizer.Template attach(Synthesizer.Template template,LogicGraph graph,StatePlan state) {
        if(graph.symbols==null)return template;
        var gates=graph.nodes.stream().map(n->new Gate(n.name(),n.kind(),n.a(),n.b(),n.origin().span().start())).toList();
        var registers=state==null?List.<Register>of():state.registers().stream()
                .map(r->new Register(r.read(),r.next(),r.inhibit(),r.source().span())).toList();
        var data=new LogicOrigins(1,graph.symbols,gates,registers,state==null?null:state.clock());
        template.logic().add("origins",Json.GSON.toJsonTree(data));
        return template;
    }
}
