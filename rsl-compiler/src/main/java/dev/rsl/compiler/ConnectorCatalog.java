package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.lang.Ast.Decl;
import dev.rsl.lang.Ast.Expr;
import java.util.*;

import static dev.rsl.compiler.Sources.error;

/** A connector alias belongs to a specific package in the lock, just like a module import. */
final class ConnectorCatalog {
    record Binding(String alias,String owner,String version,Decl entry,String input,String output) {}
    private final Map<String,Map<String,JsonObject>> declarations=new TreeMap<>();

    ConnectorCatalog(String lock) {
        if(lock==null || lock.isBlank())return;
        var data=JsonParser.parseString(lock).getAsJsonObject();
        index(PackageGraph.LOCAL,data);
        for(var item:data.getAsJsonObject("packages").entrySet()) {
            var pin=item.getValue().getAsJsonObject();
            index(pin.get("id").getAsString()+"@"+pin.get("version").getAsString(),pin);
        }
    }

    private void index(String owner,JsonObject pin) {
        if(!pin.has("connectors"))return;
        var names=declarations.computeIfAbsent(owner,k->new TreeMap<>());
        pin.getAsJsonObject("connectors").entrySet().forEach(e->names.put(e.getKey(),e.getValue().getAsJsonObject()));
    }

    Binding find(String owner,String selector,Expr site,PackageGraph graph,Map<String,Decl> definitions) {
        var rule=declarations.getOrDefault(owner,Map.of()).get(selector);
        if(rule==null && selector.contains(".")) {
            var module=graph.imported(owner,selector);
            if(module==null)return null;
            owner=module.owner();
            rule=declarations.getOrDefault(owner,Map.of()).get(module.path());
        }
        if(rule==null)return null;
        String entry=rule.get("entry").getAsString();
        int at=entry.lastIndexOf('.');
        if(at<1)throw error(site,"CONNECTOR_ENTRY","需要模块限定的连接体入口 "+entry);
        var module=graph.imported(owner,entry.substring(0,at));
        var target=module==null?null:definitions.get(module.identity(entry.substring(at+1)));
        if(target==null || !Set.of("component","machine","redstone").contains(target.kind()))
            throw error(site,"CONNECTOR_ENTRY",entry+" 不存在或没有可连接的公开接口");
        if(!module.owner().equals(PackageGraph.LOCAL) && !target.exported())
            throw error(site,"PRIVATE_DECLARATION","连接体需要公开 "+entry);
        return new Binding(selector,owner,rule.get("version").getAsString(),target,
                rule.get("input").getAsString(),rule.get("output").getAsString());
    }
}
