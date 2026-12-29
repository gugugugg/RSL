package dev.rsl.logic;

import dev.rsl.lang.Ast;
import java.util.*;

import static dev.rsl.logic.Synthesizer.error;

/** Every next-state expression reads the old bank. A change bit gates a single physical clock pulse. */
record StatePlan(String clock,Map<String,Integer> timing,List<Register> registers,Ast.Block contract) {
    record Register(int read,int next,int inhibit,boolean initial,Ast.Node source) {}

    static StatePlan lower(LogicGraph graph,Ast.Block body) {
        var states=new LinkedHashMap<String,Ast.Binding>();
        var clocks=new LinkedHashMap<String,String>();
        var updates=new LinkedHashMap<String,List<Ast.Assign>>();
        var owner=new LinkedHashMap<String,Ast.Block>();
        var edges=new ArrayList<Ast.Block>();
        var contracts=new LinkedHashMap<String,Ast.Block>();
        for(var stmt:body.body()) {
            if(stmt instanceof Ast.Binding b && b.kind().equals("state"))states.put(b.name(),b);
            if(!(stmt instanceof Ast.Block block))continue;
            String clock=ClockContracts.clock(block);
            var p=graph.ports.get(clock);
            if(p==null || !p.direction().equals("input") || !p.type().equals("Clock"))
                throw error(block,"CLOCK_INPUT "+clock);
            if(block.kind().equals("timing")) {
                if(contracts.putIfAbsent(clock,block)!=null)throw error(block,"TIMING_DUPLICATE "+clock);
                continue;
            }
            edges.add(block);
            for(var nested:block.body()) {
                if(!(nested instanceof Ast.Assign a))
                    throw error(nested,"REGISTER_ASSIGN 需要寄存器赋值");
                String name=LogicGraph.targetName(a.target());
                var old=owner.putIfAbsent(name,block);
                if(old!=null && old!=block)throw error(a,"MULTI_DRIVER "+name+" 已属于另一沿块 "+old.span().location());
                updates.computeIfAbsent(name,k->new ArrayList<>()).add(a);
                clocks.put(name,clock);
            }
        }
        for(var update:updates.entrySet())if(!states.containsKey(update.getKey()))
            throw error(update.getValue().getFirst(),"REGISTER_ASSIGN 未声明的状态 "+update.getKey());
        for(var entry:states.entrySet())if(!clocks.containsKey(entry.getKey())) {
            if(edges.size()!=1)throw error(entry.getValue(),"REGISTER_ASSIGN 无法确定 "+entry.getKey()+" 所属的沿块");
            clocks.put(entry.getKey(),ClockContracts.clock(edges.getFirst()));
        }
        var result=new ArrayList<Register>();
        Map<Integer,String> domain=new HashMap<>();
        for(var e:states.entrySet())for(int id:graph.named(e.getKey(),e.getValue()).bits())domain.put(id,clocks.get(e.getKey()));
        for(var entry:states.entrySet()) {
            String name=entry.getKey(),clock=clocks.get(name);
            var binding=entry.getValue();
            var read=graph.named(name,binding);
            var initial=graph.expr(binding.value(),read.type());
            LogicGraph.require(initial,read.type(),binding);
            var next=new ArrayList<>(read.bits());
            var writers=new Ast.Assign[read.bits().size()];
            for(var update:updates.getOrDefault(name,List.of())) {
                var target=graph.target(update.target(),read.type());
                var need=target.indexed()?new LogicGraph.Width(target.indices().size(),false):read.type();
                var value=graph.expr(update.value(),need);
                LogicGraph.require(value,need,update);
                for(int i=0;i<target.indices().size();i++) {
                    int bit=target.indices().get(i);
                    if(writers[bit]!=null)throw error(update,"MULTI_DRIVER "+name+"["+bit+"] 已由 "+
                            writers[bit].span().location()+" 写入");
                    writers[bit]=update;
                    next.set(bit,value.bit(i));
                }
            }
            for(int i=0;i<read.bits().size();i++) {
                if(initial.bit(i)>1)throw error(binding,"REGISTER_INIT 初始值必须在编译期确定");
                Ast.Node update=writers[i]==null ? binding : writers[i];
                domainCheck(next.get(i),domain,clock,graph,update,new HashSet<>());
                int toggle=graph.xor(read.bit(i),next.get(i),update);
                // Each pin needs its own inverter column even when another register has the same enable.
                int id=graph.nodes.size();
                graph.nodes.add(new LogicGraph.Node("nand","inhibit."+graph.nodes.get(read.bit(i)).name(),toggle,toggle,update));
                result.add(new Register(read.bit(i),next.get(i),id,initial.bit(i)==1,update));
            }
        }
        var distinct=new LinkedHashSet<>(clocks.values());
        if(!contracts.keySet().equals(distinct))throw error(body,"TIMING_MISSING "+distinct);
        if(distinct.size()!=1)throw error(body,"STORAGE_MISSING 多个独立时钟域需要分别放置寄存器组");
        var clock=distinct.iterator().next();
        var contract=contracts.get(clock);
        return new StatePlan(clock,ClockContracts.timing(contract,graph.params),List.copyOf(result),contract);
    }

    private static void domainCheck(int id,Map<Integer,String> domain,String clock,LogicGraph graph,
                                    Ast.Node where,Set<Integer> visited) {
        if(!visited.add(id))return;
        String source=domain.get(id);
        if(source!=null && !source.equals(clock))
            throw error(where,"CDC_BRIDGE_REQUIRED "+source+" -> "+clock+" 缺少同步或握手实现");
        var n=graph.nodes.get(id);
        if(n.kind().equals("input") && n.origin() instanceof Ast.Port p && p.type().equals("Clock"))
            throw error(where,"CLOCK_AS_DATA "+n.name()+" 不能作为普通数据采样");
        if(n.kind().equals("nand")) {
            domainCheck(n.a(),domain,clock,graph,where,visited);
            domainCheck(n.b(),domain,clock,graph,where,visited);
        }
    }
}
