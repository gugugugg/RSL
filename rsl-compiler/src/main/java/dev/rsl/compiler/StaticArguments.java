package dev.rsl.compiler;

import dev.rsl.lang.Ast.Node;
import dev.rsl.lang.Ast.Param;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static dev.rsl.compiler.Sources.error;

/** Follow a compile-time requirement back through each actual argument, including recursive calls. */
final class StaticArguments {
    private record Argument(Node site,SemanticType value) {}
    private final Map<Param,List<Argument>> callers=new IdentityHashMap<>();
    private final Map<Param,Node> requirements=new IdentityHashMap<>();
    private final ArrayDeque<Param> pending=new ArrayDeque<>();

    void require(Node site,SemanticType value) {
        for (Param p:value.inputs())
            if (requirements.putIfAbsent(p,site)==null) pending.addLast(p);
    }

    void pass(Param formal,Node site,SemanticType actual) {
        if (actual.dynamic() || !actual.inputs().isEmpty())
            callers.computeIfAbsent(formal,k -> new ArrayList<>()).add(new Argument(site,actual));
    }

    void check() {
        while (!pending.isEmpty()) {
            Param p=pending.removeFirst();
            Node entry=requirements.get(p);
            for (Argument arg:callers.getOrDefault(p,List.of())) {
                if (arg.value.dynamic())
                    throw error(arg.site,"PHASE","形参 "+p.name()+" 用于 "+entry.span().location()+
                            " 的编译期常量，不能传入运行信号或试验观测值");
                require(entry,arg.value);
            }
        }
    }
}
