package dev.rsl.logic;

import dev.rsl.lang.Ast;
import dev.rsl.lang.Values;

import java.util.*;

import static dev.rsl.logic.Synthesizer.error;

/** Closed time intervals measured at the actual input/output contacts, in game ticks. */
public final class ClockContracts {
    private ClockContracts() {}

    public record Window(long first,long last) {
        public Window {
            if(first>last)throw new IllegalArgumentException("TIMING_WINDOW 不存在共同稳定区间 ["+first+","+last+"]");
        }
        public boolean covers(Window needed) { return first<=needed.first && last>=needed.last; }
        public Window after(long earliestDelay,long latestDelay) {
            if(earliestDelay<0 || earliestDelay>latestDelay)throw new IllegalArgumentException("TIMING_DELAY 布线延迟上下界不合法");
            return new Window(first+latestDelay,last+earliestDelay);
        }
    }
    public static void transfer(String from,String to,Window data,long edge,int setup,int hold,
                                long earliestWire,long latestWire) {
        if(!from.equals(to))throw new IllegalArgumentException("CDC_BRIDGE_REQUIRED "+from+" -> "+to+" 缺少同步或握手实现");
        Window received=data.after(earliestWire,latestWire);
        Window need=new Window(edge-setup,edge+hold);
        if(!received.covers(need))
            throw new IllegalArgumentException((received.first>need.first?"SETUP":"HOLD")+" 稳定 "+received+" 不能覆盖 "+need);
    }

    public static String clock(Ast.Block block) {
        if(block.subject() instanceof Ast.Call call && call.callee() instanceof Ast.Name n && n.name().equals("rising")
                && call.args().size()==1 && call.args().getFirst().value() instanceof Ast.Name clk)return clk.name();
        throw error(block,"CLOCK_EDGE 需要 on rising(clock)");
    }

    public static Map<String,Integer> timing(Ast.Block block,Map<String,Object> params) {
        var required=Set.of("setup","hold","validAfter","minPeriod");
        var result=new LinkedHashMap<String,Integer>();
        for(var stmt:block.body()) {
            if(!(stmt instanceof Ast.Assign a) || !(a.target() instanceof Ast.Name n) ||
                    !(required.contains(n.name()) || Set.of("minHigh","minLow").contains(n.name())))
                throw error(stmt,"TIMING_FIELD 无法识别的时序要求");
            Object value=a.value() instanceof Ast.Literal l?Values.literal(l):
                    a.value() instanceof Ast.Name k?params.get(k.name()):null;
            if(!Values.isTime(value))throw error(stmt,"TIMING_UNIT "+n.name()+" 需要游戏时长");
            int ticks;
            try { ticks=Values.ticks(value); }
            catch(IllegalArgumentException | ArithmeticException invalid) {
                throw error(a.value(),"TIMING_UNIT "+n.name()+" 需整游戏刻，"+invalid.getMessage());
            }
            if(ticks==0 && Set.of("minHigh","minLow","minPeriod").contains(n.name()))
                throw error(a.value(),"TIMING_FIELD "+n.name()+" 需要正时长");
            if(ticks<0 || result.putIfAbsent(n.name(),ticks)!=null)throw error(stmt,"TIMING_FIELD "+n.name());
        }
        if(!result.keySet().containsAll(required)||result.get("validAfter")>=result.get("minPeriod"))
            throw error(block,"TIMING_WINDOW 需要 setup、hold、validAfter < minPeriod");
        if((long)result.getOrDefault("minHigh",0)+result.getOrDefault("minLow",0)>result.get("minPeriod"))
            throw error(block,"CLOCK_WIDTH 最短高低脉宽之和超过声明周期");
        return Collections.unmodifiableMap(result);
    }

    public static void satisfy(Map<String,Integer> required,Map<String,Integer> actual) {
        for(var field:required.entrySet()) {
            var bound=actual.get(field.getKey());
            if(bound==null || bound>field.getValue())
                throw new IllegalArgumentException("TIMING_UNSAT "+field.getKey()+" 允许 "+field.getValue()+
                        "gt，实现需要 "+(bound==null?"未声明":bound+"gt"));
        }
    }
}
