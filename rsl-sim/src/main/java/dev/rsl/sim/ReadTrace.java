package dev.rsl.sim;

import com.google.gson.JsonObject;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.sim.TimingTrace.*;

/** A one-way tap into an actual evaluation. No expression in this record is executable here. */
final class ReadTrace implements ValueProgram.Observer {
    record Probe(String part,Pos pos,JsonObject sample) {}
    record EventWindow(int fromGt,int afterSeq,boolean complete) {}
    record Comparison(JsonObject expression,int from,int split,int end,Object left,Object right,Object result) {}
    record Branch(JsonObject expression,String selected,String skipped,int gt) {}

    /** A run of consecutive boundaries or equally spaced same-phase samples.
     * Starting another run on a missing observation keeps gaps explicit. */
    static final class Span {
        final long first;
        long last,step;
        final Integer level;
        Span(long at,Integer value) { first=last=at;level=value; }
        boolean extend(long at,Integer value) {
            long distance=at-last;
            if(!Objects.equals(value,level) || distance<=0 || step!=0 && step!=distance)return false;
            step=distance;
            last=at;
            return true;
        }
    }
    static final class Inputs {
        final List<Probe> probes=new ArrayList<>();
        final Map<String,List<Span>> samples=new LinkedHashMap<>();
        final List<JsonObject> events=new ArrayList<>();
        EventWindow window;
    }
    record Read(JsonObject query,int gt,String phase,Object value,String missing,Inputs inputs,int fromGt) {
        /** Only compress identical consecutive reads. Reached selectors, contact
         * levels, and physical positions must agree, not just the computed total. */
        boolean follows(Read prior) {
            if(gt!=prior.gt+1L || !phase.equals(prior.phase) || !query.equals(prior.query)
                    || missing!=null || prior.missing!=null || !Objects.equals(value,prior.value)
                    || inputs.window!=null || prior.inputs.window!=null)return false;
            String op=text(query,"op");
            if(op.equals("value")) {
                if(!inputs.samples.keySet().equals(prior.inputs.samples.keySet()))return false;
                for(var e:inputs.samples.entrySet()) {
                    var before=prior.inputs.samples.get(e.getKey());
                    if(before.size()!=1 || e.getValue().size()!=1
                            || !Objects.equals(e.getValue().getFirst().level,before.getFirst().level))return false;
                }
                return true;
            }
            if(inputs.probes.isEmpty() || inputs.probes.size()!=prior.inputs.probes.size())return false;
            for(int i=0;i<inputs.probes.size();i++) {
                var a=inputs.probes.get(i);var b=prior.inputs.probes.get(i);
                if(!a.part.equals(b.part) || !a.pos.equals(b.pos) || a.sample==null || b.sample==null)return false;
                for(String field:List.of("dimension","world","loaded","block"))
                    if(!Objects.equals(a.sample.get(field),b.sample.get(field)))return false;
                if(op.equals("quantity") && (!Objects.equals(a.sample.get("quantity"),b.sample.get("quantity"))
                        || !Objects.equals(a.sample.get("stacks"),b.sample.get("stacks"))))return false;
                if(op.equals("entityCount") && !Objects.equals(a.sample.get("entityCounts"),b.sample.get("entityCounts")))return false;
            }
            return true;
        }
    }
    final List<Read> reads=new ArrayList<>();
    final List<Comparison> comparisons=new ArrayList<>();
    final List<Branch> branches=new ArrayList<>();
    private Inputs inputs=new Inputs();
    private int gt,frameStart,previousStart=-1;
    private List<Comparison> firstMissing;
    private int missingAt;
    Object value;

    void begin(int tick) {
        gt=tick;
        frameStart=reads.size();
        comparisons.clear();
    }
    void finish(AssertionRead.Result result) {
        if(firstMissing==null && "INCONCLUSIVE".equals(result.status())) {
            firstMissing=List.copyOf(comparisons);
            missingAt=gt;
        }
        int count=reads.size()-frameStart;
        if(previousStart>=0 && count>0 && frameStart-previousStart==count
                && !result.status().equals("INCONCLUSIVE") && consecutive()) {
            for(int i=0;i<count;i++) {
                var previous=reads.get(previousStart+i);var current=reads.get(frameStart+i);
                for(var channel:current.inputs.samples.values()) {
                    var span=channel.getFirst();
                    var range=new Span(boundary(previous.fromGt,current.phase),span.level);
                    range.step=2;range.last=span.last;
                    channel.set(0,range);
                }
                reads.set(previousStart+i,new Read(current.query,gt,current.phase,current.value,null,current.inputs,previous.fromGt));
            }
            reads.subList(frameStart,reads.size()).clear();
            comparisons.replaceAll(c->new Comparison(c.expression,c.from-count,c.split-count,c.end-count,c.left,c.right,c.result));
        } else previousStart=result.status().equals("INCONCLUSIVE")?-1:frameStart;
    }
    private boolean consecutive() {
        for(int i=frameStart;i<reads.size();i++)
            if(!reads.get(i).follows(reads.get(previousStart+i-frameStart)))return false;
        return true;
    }
    void select(int tick,Object value) {
        this.value=value;
        if(firstMissing!=null && tick==missingAt && tick!=gt) {
            comparisons.clear();
            comparisons.addAll(firstMissing);
        }
    }
    @Override public int mark() { return reads.size(); }
    @Override public void read(JsonObject query,int gt,String phase,Object value,RuntimeException error) {
        String missing=error==null?null:Objects.requireNonNullElse(error.getMessage(),error.getClass().getSimpleName());
        reads.add(new Read(query,gt,phase,value,missing,inputs,gt));
        inputs=new Inputs();
    }
    @Override public void comparison(JsonObject expr,int from,int split,Object left,Object right,Object result) {
        comparisons.add(new Comparison(expr,from,split,reads.size(),left,right,result));
    }
    @Override public void branch(JsonObject expr,String selected,String skipped) {
        branches.add(new Branch(expr,selected,skipped,gt));
    }
    @Override public void sample(String port,int gt,String phase,Integer level) {
        var list=inputs.samples.computeIfAbsent(port,k->new ArrayList<>());
        long at=boundary(gt,phase);
        if(list.isEmpty() || !list.getLast().extend(at,level))list.add(new Span(at,level));
    }
    @Override public void probe(String part,Pos pos,JsonObject row) { inputs.probes.add(new Probe(part,pos,row)); }
    @Override public void eventWindow(int fromGt,int afterSeq,boolean complete) {
        inputs.window=new EventWindow(fromGt,afterSeq,complete);
    }
    @Override public void event(JsonObject event) { inputs.events.add(event); }
}
