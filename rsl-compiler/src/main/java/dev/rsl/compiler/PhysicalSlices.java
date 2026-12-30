package dev.rsl.compiler;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.route.WorkBudget;

import java.util.*;

/** A layout is a dictionary and a stable list of placement references. Slices
 * own disjoint sets of addresses within one part. Source order is the output
 * order even when two distant pieces are processed in a different order. */
final class PhysicalSlices {
    record Layout(IrPipeline.Template[] templates,int[] refs,Pos[] positions) {
        static Layout pack(Collection<Blueprint.Cell> cells) {
            var dictionary=new LinkedHashMap<IrPipeline.Template,Integer>();
            int[] refs=new int[cells.size()];
            var positions=new Pos[refs.length];
            int i=0;
            for(var c:cells) {
                var t=new IrPipeline.Template(c.part(),c.block(),c.state(),c.owner(),c.sources());
                refs[i]=dictionary.computeIfAbsent(t,ignored->dictionary.size());
                positions[i++]=c.pos();
            }
            return new Layout(dictionary.keySet().toArray(IrPipeline.Template[]::new),refs,positions);
        }
        static Layout read(JsonObject layout) {
            var templates=Json.GSON.fromJson(layout.get("templates"),IrPipeline.Template[].class);
            var stamps=layout.getAsJsonArray("stamps");
            int[] refs=new int[stamps.size()];
            var positions=new Pos[refs.length];
            for(int i=0;i<refs.length;i++) {
                var stamp=Json.GSON.fromJson(stamps.get(i),IrPipeline.Stamp.class);
                refs[i]=stamp.template();
                positions[i]=stamp.at();
            }
            return new Layout(templates,refs,positions);
        }
        List<IrPipeline.Stamp> stamps() {
            return new AbstractList<>() {
                public IrPipeline.Stamp get(int i) { return new IrPipeline.Stamp(refs[i],positions[i]); }
                public int size() { return refs.length; }
            };
        }
        void expand(JsonObject layout) {
            layout.add("templates",Json.GSON.toJsonTree(templates));
            layout.add("stamps",Json.GSON.toJsonTree(stamps()));
        }
    }

    private record Region(String part,int x,int y,int z) {}
    private static final class Batch {
        int head=-1,count;
    }
    record Result(List<Blueprint.Cell> cells,JsonObject scheduling) {}

    /** Only the slice being materialized holds an address set. Neighbours,
     * shared owners and motion constraints are checked on the full candidate. */
    static Result materialize(Layout packed,IncrementalLayout.Reuse reuse,WorkBudget budget,String entry,boolean sliced) {
        int size=packed.refs.length;
        budget.spend(WorkBudget.Kind.PHYSICAL,size-reuse.count(),"materialize "+entry);
        int span=sliced?Integer.getInteger("rsl.sliceSections",2):0;
        if(sliced && span<1)throw new IllegalArgumentException("SLICE_SCHEDULE rsl.sliceSections 需要正整数");
        var regions=new LinkedHashMap<Region,Batch>();
        int[] next=new int[size];
        for(int i=size-1;i>=0;i--) {
            if((i&4095)==0)budget.checkpoint("index layout "+entry);
            var p=packed.positions[i];
            var t=packed.templates[packed.refs[i]];
            var key=sliced?new Region(t.part(),Math.floorDiv(p.x()>>4,span),
                    Math.floorDiv(p.y()>>4,span),Math.floorDiv(p.z()>>4,span)):new Region(t.part(),0,0,0);
            var batch=regions.computeIfAbsent(key,ignored->new Batch());
            next[i]=batch.head;
            batch.head=i;
            batch.count++;
        }
        var assembled=new Blueprint.Cell[size];
        int peak=0,duplicate=size;
        for(var batch:regions.values()) {
            budget.checkpoint("physical slice "+entry);
            var written=HashSet.<Pos>newHashSet(batch.count);
            peak=Math.max(peak,batch.count);
            for(int i=batch.head;i!=-1;i=next[i]) {
                var at=packed.positions[i];
                var t=packed.templates[packed.refs[i]];
                if(!written.add(at))duplicate=Math.min(duplicate,i);
                var cell=reuse.cell(t.part(),at);
                assembled[i]=cell!=null?cell:new Blueprint.Cell(t.part(),at,t.block(),t.state(),t.owner(),t.sources());
            }
        }
        if(duplicate<size) {
            var c=assembled[duplicate];
            throw new IllegalArgumentException("IR_DUPLICATE_WRITE "+c.part()+"/"+c.pos().key());
        }
        var info=Json.obj("sectionsPerAxis",span,"slices",regions.size(),"peakActiveSlices",size==0?0:1,
                "peakActiveCells",peak,"layoutReferences",size,"reusedCells",reuse.count(),
                "newCells",size-reuse.count(),"assembledCells",size);
        return new Result(Arrays.asList(assembled),info);
    }
}
