package dev.rsl.logic;

import dev.rsl.route.WorkBudget;
import java.util.*;

/** Reduced ordered Boolean decision diagrams shared by both networks, using one variable per physical bit. */
public final class LogicEquivalence {
    private record Node(int variable,int low,int high) {}
    private record Pair(int a,int b) {}
    private final WorkBudget budget;
    private final List<Node> nodes=new ArrayList<>();
    private final Map<Node,Integer> unique=new HashMap<>();
    private final Map<Pair,Integer> computed=new HashMap<>();
    private final Map<String,Integer> variables=new LinkedHashMap<>();

    private LogicEquivalence(WorkBudget budget) {
        this.budget=budget;
        nodes.add(new Node(Integer.MAX_VALUE,0,0));
        nodes.add(new Node(Integer.MAX_VALUE,1,1));
    }

    public static String check(Synthesizer.Prepared original,Synthesizer.Prepared candidate,WorkBudget budget) {
        if(original==null)return "declaredInterface";
        if(original==candidate)return "sameEquations";
        if(candidate==null)return "physicalEvidenceRequired";
        var proof=new LogicEquivalence(budget);
        var pins=new TreeSet<String>(Comparator.comparingInt(LogicEquivalence::lane).thenComparing(String::compareTo));
        for(var p:List.of(original,candidate))for(var g:p.nodes())if("input".equals(g.kind()))pins.add(g.name());
        for(String name:pins)proof.variables.put(name,proof.variables.size());
        if(original.state()!=null || candidate.state()!=null) {
            var a=proof.resolve(original,true);
            var b=proof.resolve(candidate,true);
            proof.comparePins(original,a,candidate,b);
            if(original.state()==null || candidate.state()==null ||
                    original.state().registers().size()!=candidate.state().registers().size())return "stateMappingRequired";
            for(int i=0;i<original.state().registers().size();i++) {
                if(original.state().registers().get(i).initial()!=candidate.state().registers().get(i).initial())
                    return "stateMappingRequired";
            }
        }
        var a=proof.resolve(original,false);
        var b=proof.resolve(candidate,false);
        proof.comparePins(original,a,candidate,b);
        if(original.state()!=null)for(int i=0;i<original.state().registers().size();i++) {
            var x=original.state().registers().get(i);
            var y=candidate.state().registers().get(i);
            if(a[x.next()]!=b[y.next()])throw new IllegalArgumentException("IMPL_BEHAVIOR 下一状态不一致，第 "+i+" 位");
        }
        return original.state()==null?"booleanEquivalence":"synchronousEquivalence";
    }

    private void comparePins(Synthesizer.Prepared a,int[] lhs,Synthesizer.Prepared b,int[] rhs) {
        var pins=new HashMap<String,Integer>();
        for(var bit:b.outputs())pins.put(bit.name(),rhs[bit.id()]);
        for(var bit:a.outputs()) {
            Integer other=pins.get(bit.name());
            if(other==null)throw new IllegalArgumentException("IMPL_PORT 缺少 "+bit.name());
            if(other!=lhs[bit.id()])throw new IllegalArgumentException(
                    "IMPL_BEHAVIOR "+bit.name()+" 不满足规格，反例 "+witness(lhs[bit.id()],other));
        }
    }

    private static int lane(String name) {
        int open=name.lastIndexOf('[');
        if(open<0 || !name.endsWith("]"))return -1;
        return Integer.parseInt(name.substring(open+1,name.length()-1));
    }

    private int[] resolve(Synthesizer.Prepared p,boolean initial) {
        int[] values=new int[p.nodes().size()];
        int reg=0;
        for(int i=0;i<p.nodes().size();i++) {
            var g=p.nodes().get(i);
            values[i]=switch(g.kind()) {
                case "constant" -> g.name().equals("1")?1:0;
                case "input" -> variable(g.name());
                case "register" -> {
                    int rank=reg++;
                    yield initial?(p.state().registers().get(rank).initial()?1:0):variable("@state["+rank+"]");
                }
                case "nand" -> nand(values[g.a()],values[g.b()]);
                default -> throw new IllegalArgumentException("LOGIC_NODE "+g.kind());
            };
        }
        return values;
    }

    private int variable(String name) {
        return intern(variables.computeIfAbsent(name,k->variables.size()),0,1);
    }

    private int intern(int variable,int low,int high) {
        if(low==high)return low;
        var key=new Node(variable,low,high);
        Integer found=unique.get(key);
        if(found!=null)return found;
        budget.spend(WorkBudget.Kind.PREPARATION,"implementation equivalence");
        int id=nodes.size();
        nodes.add(key);
        unique.put(key,id);
        return id;
    }

    private int branch(int id,int variable,boolean high) {
        var n=nodes.get(id);
        if(n.variable!=variable)return id;
        return high?n.high:n.low;
    }

    private int nand(int a,int b) {
        if(a==0 || b==0)return 1;
        if(a==1 && b==1)return 0;
        var key=new Pair(Math.min(a,b),Math.max(a,b));
        Integer found=computed.get(key);
        if(found!=null)return found;
        int v=Math.min(nodes.get(a).variable,nodes.get(b).variable);
        int low=nand(branch(a,v,false),branch(b,v,false));
        int high=nand(branch(a,v,true),branch(b,v,true));
        int id=intern(v,low,high);
        computed.put(key,id);
        return id;
    }

    private Map<String,Boolean> witness(int a,int b) {
        var pins=new ArrayList<>(variables.keySet());
        var assignment=new LinkedHashMap<String,Boolean>();
        while(a>1 || b>1) {
            int v=Math.min(nodes.get(a).variable,nodes.get(b).variable);
            boolean high=branch(a,v,false)==branch(b,v,false);
            assignment.put(pins.get(v),high);
            a=branch(a,v,high);b=branch(b,v,high);
        }
        return assignment;
    }
}
