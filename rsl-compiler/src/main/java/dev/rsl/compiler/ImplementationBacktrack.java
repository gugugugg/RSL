package dev.rsl.compiler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.lang.Ast;
import dev.rsl.lang.SyntaxError;
import dev.rsl.logic.ImplSelector;
import dev.rsl.route.WorkBudget;
import java.util.*;

/** Search the actual choice points reached while lowering, including choices inside a library implementation. */
final class ImplementationBacktrack implements AutoCloseable {
    private static final ThreadLocal<ImplementationBacktrack> ACTIVE=new ThreadLocal<>();
    private final ImplementationBacktrack enclosing=ACTIVE.get();
    private final LayoutFrontier local=LayoutFrontier.local();
    private record Choice(String id,List<String> names,int index) {}
    private final List<Choice> decisions=new ArrayList<>();
    private final Map<String,String> forced=new LinkedHashMap<>();
    private final Map<String,Integer> occurrences=new HashMap<>();
    private final JsonArray rejected=new JsonArray();
    private SyntaxError stalled;

    ImplementationBacktrack() { ACTIVE.set(this); LayoutFrontier.start(forced); }

    static <T> void constrain(String path, Ast.Decl decl, List<ImplSelector.Option<T>> eligible) {
        var state=ACTIVE.get();
        if(state==null || eligible.size()<2)return;
        var names=ImplSelector.choose(eligible).alternatives().stream().map(ImplSelector.Option::name).distinct().toList();
        if(names.size()<2)return;
        String base=path+"@"+decl.span().location();
        int visit=state.occurrences.merge(base,1,Integer::sum);
        // Two enclosing alternatives can both instantiate the same declaration at the same path.
        String id=visit==1?base:base+"#"+visit;
        int index=Math.max(0,names.indexOf(state.forced.getOrDefault(id,names.getFirst())));
        state.decisions.add(new Choice(id,names,index));
        if(index!=0)eligible.removeIf(option->!option.name().equals(names.get(index)));
    }

    void advance(SyntaxError failure, WorkBudget work) {
        switch(failure.code()) {
            case "SEARCH_STALLED" -> stalled=failure;
            case "BOUNDS","NO_SOLUTION","CONFLICT","SUPPORT","DOCK","OVERLAP","MISSING_IMPL",
                    "IMPL_FIT","WIRE_SHORT","CLEARANCE","COLLISION","OCCUPIED","ORIENTATION","HARD_CONSTRAINT" -> {}
            default -> throw failure;
        }
        String retry=LayoutFrontier.retryPlacement(work);
        if(retry!=null) {
            rejected.add(Json.obj("retry",retry,"code",failure.code(),"reason",failure.getMessage(),"source",failure.span()));
            forced.clear();
            for(var choice:decisions)forced.put(choice.id(),choice.names().get(choice.index()));
            decisions.clear();
            occurrences.clear();
            return;
        }
        for(int i=decisions.size()-1;i>=0;i--) {
            var choice=decisions.get(i);
            if(choice.index()+1==choice.names().size())continue;
            String next=choice.names().get(choice.index()+1);
            work.spend(WorkBudget.Kind.BACKTRACK,"retry "+choice.id()+" with "+next);
            rejected.add(Json.obj("instance",choice.id(),"previous",choice.names().get(choice.index()),
                    "retry",next,"code",failure.code(),"reason",failure.getMessage(),"source",failure.span()));
            // Discard the suffix. Changing an enclosing implementation can replace its entire subtree.
            forced.clear();
            for(var entry:decisions.subList(0,i))forced.put(entry.id(),entry.names().get(entry.index()));
            forced.put(choice.id(),next);
            decisions.clear();
            occurrences.clear();
            LayoutFrontier.retry();
            return;
        }
        if(stalled!=null)throw stalled;
        throw failure;
    }

    void report(JsonObject metadata) {
        for(var choice:decisions)LayoutFrontier.keep(choice.id(),choice.names().get(choice.index()));
        if(!rejected.isEmpty())metadata.add("implementationBacktracks",rejected);
    }

    @Override public void close() {
        if(local!=null)local.close();
        if(enclosing==null)ACTIVE.remove(); else ACTIVE.set(enclosing);
    }
}
