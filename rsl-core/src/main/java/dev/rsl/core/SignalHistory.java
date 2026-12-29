package dev.rsl.core;

import com.google.gson.JsonObject;
import java.util.*;
import java.util.function.IntConsumer;
import static dev.rsl.core.Numbers.*;
import static dev.rsl.core.ValueProgram.Tag;

/** Boundary reads shared by a live action and the independent report replay. */
public final class SignalHistory {
    private SignalHistory() {}

    @FunctionalInterface public interface Reader {
        Object sample(int gt,String phase);
    }

    public record Edge(int gt,String phase) {
        public Tag result() {
            var value=new ValueProgram.Fields("Edge",Map.of("time",duration(gt),"phase",phase));
            return new Tag("Ok",new Tag("Some",value));
        }
    }

    public static Tag missing(String message) {
        return new Tag("Err",new ValueProgram.Fields("EvidenceGap",Map.of("message",message)));
    }

    public static Tag result(Edge edge) {
        return edge==null?new Tag("Ok",new Tag("None")):edge.result();
    }

    /** The initial value is a baseline, never a transition. At an action the last sealed
     * boundary is pre(gt). A phase constraint must not skip an earlier edge. */
    public static Edge first(boolean rising,int gt,String phase,Reader reader) {
        return first(rising,0,gt,phase,reader);
    }
    public static Edge first(boolean rising,int baseline,int gt,String phase,Reader reader) {
        boolean prior=high(reader.sample(baseline,"pre"));
        for (int tick=baseline;tick<=gt;tick++) for (String at:List.of("pre","post")) {
            if (tick==baseline && at.equals("pre")) continue;
            if (tick==gt && at.equals("post") && !phase.equals("post")) break;
            boolean current=high(reader.sample(tick,at));
            if (current!=prior && current==rising) return new Edge(tick,at);
            prior=current;
        }
        return null;
    }

    private static boolean high(Object value) {
        return value instanceof Boolean b?b:value instanceof Bits bits?
                bits.value().signum()!=0:integer(value)!=0;
    }

    public static Object query(JsonObject e,int gt,String phase,Reader reader,IntConsumer violation) {
        String op=e.get("op").getAsString();
        if (op.equals("lastChange")) {
            Object prior=reader.sample(0,"pre");
            Integer last=null;
            for (int tick=0;tick<=gt;tick++) {
                for (String at:List.of("pre","post")) {
                    if (tick==gt && at.equals("post") && !phase.equals("post")) break;
                    Object sample=reader.sample(tick,at);
                    if (!Aggregates.equal(prior,sample)) last=tick;
                    prior=sample;
                }
            }
            return new Tag("Ok",last==null?new Tag("None"):new Tag("Some",duration(last)));
        }
        var times=times(e);
        boolean history=op.equals("history");
        var samples=history?new ArrayList<>():null;
        Object expected=e.has("expected")?Aggregates.decode(e.get("expected")):null;
        if (!times.isEmpty() && phase.equals("action")) {
            int last=ticks(times.getLast());
            if (Math.max(ticks(times.start()),last)>=gt)
                throw new IllegalArgumentException("TEST_PHASE 动作阶段尚未取得所需 post 边界");
        }
        for (var item:times) {
            int tick=ticks(item);
            Object actual=reader.sample(tick,"post");
            if (history) {
                samples.add(actual);
                continue;
            }
            boolean matches;
            if (expected!=null) matches=Aggregates.equal(expected,actual);
            else {
                matches=high(actual)==e.get("predicate").getAsString().equals("heldHigh");
            }
            if (!matches) {
                violation.accept(tick);
                return false;
            }
        }
        return history?new Tag("Ok",List.of(List.copyOf(samples))):true;
    }

    private static Aggregates.Progression times(JsonObject e) {
        if (e.has("range")) return ((Aggregates.RangeValue)Aggregates.decode(e.get("range"))).progression();
        return Aggregates.range(duration(e.get("from").getAsInt()),duration(e.get("to").getAsInt()),true,
                duration(e.has("step")?e.get("step").getAsInt():1));
    }
}

