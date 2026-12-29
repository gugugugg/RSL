package dev.rsl.tools;

import dev.rsl.compiler.LayoutFrontier;
import dev.rsl.compiler.RslCompiler.Output;
import dev.rsl.route.PlacementMetrics;
import dev.rsl.route.PlacementOrder;
import dev.rsl.route.WorkBudget;
import java.util.*;

/** A preference outside a child is evaluated on the assembled machine, before
 * the child's own preferences. Keep only incomparable or tied complete products. */
final class LayoutProducts {
    private record Scored(Output output,PlacementOrder order) {
        static Scored of(Output output) {
            var machine=output.blueprint();
            return new Scored(output,PlacementOrder.assembly(machine.metadata(),new PlacementMetrics(machine)));
        }
        boolean betterThan(Scored other) {
            return order.compare(other.order)==-1;
        }
    }
    private final Output original;
    private final LayoutFrontier frontier;
    private final WorkBudget work;
    private final Iterator<Scored> ranked;
    private WorkBudget.Stop interruption;

    LayoutProducts(Output original,LayoutFrontier frontier,WorkBudget work) {
        this.original=original;
        this.frontier=frontier;
        this.work=work;
        if(!frontier.compareAtAssembly()) {
            ranked=null;
            return;
        }
        var choices=new ArrayList<Scored>();
        choices.add(Scored.of(original));
        try {
            for(var next=frontier.next(original,work);next!=null;next=frontier.next(original,work)) {
                var candidate=Scored.of(next);
                if(choices.stream().anyMatch(other->other.betterThan(candidate)))continue;
                choices.removeIf(candidate::betterThan);
                choices.add(candidate);
            }
        } catch(WorkBudget.Stop stop) {
            interruption=stop;
        }
        ranked=choices.iterator();
    }

    Output first() { return ranked==null?original:ranked.next().output(); }
    Output next() {
        if(ranked==null)return frontier.next(original,work);
        if(ranked.hasNext())return ranked.next().output();
        if(interruption!=null)throw interruption;
        return null;
    }
}
