package dev.rsl.compiler;

import dev.rsl.core.Blueprint.Source;
import dev.rsl.core.Semantics;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Parser;
import dev.rsl.lang.ModuleScope;
import dev.rsl.lang.Lexer;
import dev.rsl.lang.SyntaxError;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class Sources {
    final Map<String,String> files;
    final Map<String,Program> programs = new LinkedHashMap<>();
    final Map<String,Decl> defs = new TreeMap<>();
    final Map<String,Map<String,Decl>> scopes = new LinkedHashMap<>();
    private final Map<String,PackageGraph.Module> owners = new HashMap<>();
    private final Map<PackageGraph.Module,Map<String,Decl>> modules = new HashMap<>();
    private final Map<Decl,String> identities = new IdentityHashMap<>();
    private final Map<Decl,String> qualified = new IdentityHashMap<>();
    private final Map<Decl,Set<Decl>> references = new IdentityHashMap<>();
    private final Map<String,Decl> entries = new TreeMap<>();
    private final Map<String,Decl> privateEntries = new TreeMap<>();
    private final PackageGraph graph;
    private final ConnectorCatalog connectors;

    Sources(Map<String,String> files) { this(files,""); }

    Sources(Map<String,String> files,String lock) {
        this(files,lock,null);
    }

    /** A stage archive already carries parsed declarations. Restore module identity without parsing source again. */
    Sources(Map<String,String> files,String lock,Map<String,Program> parsed) {
        graph = new PackageGraph(lock);
        connectors = new ConnectorCatalog(lock);
        this.files = new TreeMap<>(files);
        boolean compact=parsed==null && Semantics.isV4();
        var customNames=new HashSet<PackageGraph.Module>();
        if(compact)this.files.forEach((path,source) -> {
            var p=Parser.parseForBuild(path,source);
            programs.put(path,p);
            if(p.declarations().stream().anyMatch(d->cellName(d.name())))
                customNames.add(new PackageGraph.Module(graph.owner(path),p.module()));
        });
        // A module can declare block in a later file. Resolve that before freezing any node identities.
        this.files.forEach((path,source) -> {
            var p = parsed!=null?parsed.get(path):compact?programs.get(path):Parser.parse(path,source);
            var module = new PackageGraph.Module(graph.owner(path),p.module());
            if(compact && shadowedCells(p,module,customNames))p=Parser.parse(path,source);
            programs.put(path,p);
            owners.put(path,module);
            var declarations = modules.computeIfAbsent(module,k -> new TreeMap<>());
            for (var d : p.declarations()) {
                boolean registration = d.kind().equals("implementation");
                String key = registration ? "#impl:" + d.name() + ":" + d.returnType() : d.name();
                var old = declarations.putIfAbsent(key,d);
                if (old != null) throw error(d,"DUPLICATE",module.path() + "." + key + " 已在 " + old.span().location() + " 定义");
                String identity = module.identity(key);
                identities.put(d,identity);
                defs.put(identity,d);
                var paths = graph.entries(module,key);
                qualified.put(d,paths.isEmpty() ? identity : paths.getFirst());
                if (registration) continue;
                for (String entry : paths) {
                    if (!module.owner().equals(PackageGraph.LOCAL) && !d.exported()) {
                        privateEntries.put(entry,d);
                        continue;
                    }
                    var other = entries.putIfAbsent(entry,d);
                    if (other != null) throw error(d,"AMBIGUOUS_ENTRY",entry + " 已在 " + other.span().location() + " 定义，请改用不同的依赖根");
                }
            }
        });
        programs.forEach(this::bind);
    }

    private static boolean cellName(String name) {
        return "block".equals(name) || "mc".equals(name) || "self".equals(name);
    }
    private static boolean cellBinding(Stmt statement) {
        return switch(statement) {
            case Binding b -> cellName(b.name());
            case Anchor a -> cellName(a.name());
            case Port p -> cellName(p.name());
            case Expose e -> cellName(e.alias());
            case Place p -> cellName(p.alias());
            case Part p -> cellName(p.name());
            case Command c -> cellName(c.name());
            case Block b -> Set.of("readonly","pub","private").contains(b.kind()) && b.body().stream().anyMatch(Sources::cellBinding);
            default -> false;
        };
    }
    private boolean shadowedCells(Program p,PackageGraph.Module module,Set<PackageGraph.Module> customNames) {
        for(Decl d:p.declarations()) {
            if(d.body().stream().noneMatch(CellBatch.class::isInstance))continue;
            if(customNames.contains(module) || customNames.contains(graph.imported(module.owner(),"std.prelude")))return true;
            for(var imp:p.imports())
                if(cellName(imp.alias()==null?imp.path().substring(imp.path().lastIndexOf('.')+1):imp.alias()))return true;
            if(d.params().stream().anyMatch(a->cellName(a.name())) || d.generics().stream().anyMatch(a->cellName(a.name()))
                    || d.body().stream().anyMatch(Sources::cellBinding))return true;
        }
        return false;
    }

    private void bind(String file,Program program) {
        var current = owners.get(file);
        Map<String,Decl> names = new LinkedHashMap<>(modules.get(current));
        var imports = new LinkedHashMap<String,String>();
        for (var imp : program.imports()) {
            String path = imp.path();
            String alias = imp.alias() == null ? path.substring(path.lastIndexOf('.') + 1) : imp.alias();
            var conflict = names.get(alias);
            if (conflict != null) throw error(imp,"AMBIGUOUS_IMPORT",alias + " 与本模块声明 " + conflict.span().location() + " 冲突");
            var earlier = imports.putIfAbsent(alias,path);
            if (earlier != null) throw error(imp,"AMBIGUOUS_IMPORT",alias + " 已用于导入 " + earlier);
            var target = graph.imported(current.owner(),path);
            var exported = modules.get(target);
            boolean math = target != null && target.path().equals("std.math")
                    && (target.owner().startsWith("rsl/std@") || path.equals("std.math"));
            if (exported == null && !math)
                throw error(imp,"MISSING_MODULE",path + " 未在当前包或声明的依赖根中找到，请核对 rsl.lock 和显式包根");
            if (math) imports.put(alias,"std.math");
            if (exported == null) continue;
            for (var item : exported.entrySet()) {
                var d = item.getValue();
                if (d.exported()) names.put(alias + "." + item.getKey(),d);
            }
        }
        var prelude = modules.get(graph.imported(current.owner(),"std.prelude"));
        if (prelude != null) prelude.forEach((name,d) -> {
            if (d.exported() && !imports.containsKey(name)) names.putIfAbsent(name,d);
        });
        scopes.put(file,new ModuleScope(names,imports,identities,defs));
    }

    String name(Decl decl) { return qualified.get(decl); }
    String canonicalName(Decl decl) { return identities.get(decl); }

    List<String> entries(String kind) {
        return entries.entrySet().stream().filter(e -> e.getValue().kind().equals(kind)).map(Map.Entry::getKey).toList();
    }

    Decl find(String key) {
        Decl direct = entries.get(key);
        if (direct != null) return direct;
        var hidden = privateEntries.get(key);
        if (hidden != null) throw error(hidden,"PRIVATE_ENTRY",key + " 是依赖包中的私有定义");
        var matches = entries.values().stream().filter(d -> d.name().equals(key)
                && owners.get(d.span().file()).owner().equals(PackageGraph.LOCAL)).toList();
        if (matches.size()!=1) throw new IllegalArgumentException(matches.isEmpty()
                ? "未找到入口 " + key + "，请用本包或直接依赖的限定名"
                : "入口不唯一 " + key + "，请指定 " + matches.stream().map(this::name).toList());
        return matches.getFirst();
    }

    Decl resolve(Decl owner, String name, Node point) {
        var scope = visible(owner);
        var d = scope.get(name);
        if (d != null) return d;
        int dot = name.indexOf('.');
        String path = dot < 0 ? null : ModuleScope.module(scope,name.substring(0,dot));
        if (path != null) {
            var module = graph.imported(owners.get(owner.span().file()).owner(),path);
            var hidden = modules.getOrDefault(module,Map.of()).get(name.substring(dot + 1));
            if (hidden != null) throw error(point,"PRIVATE_DECLARATION",name + " 未公开，定义于 " + hidden.span().location());
        }
        throw error(point,"UNKNOWN_OR_PRIVATE",name);
    }

    Map<String,Decl> visible(Decl owner) { return scopes.get(owner.span().file()); }

    ConnectorCatalog.Binding connector(Decl owner,Expr using) {
        if(using==null)return null;
        var selector=using instanceof Call call ? call.callee() : using;
        return connectors.find(owners.get(owner.span().file()).owner(),key(selector),using,graph,defs);
    }

    /** Called when the checker resolves a declaration, including already checked and recursive calls. */
    void referenced(Decl owner, Decl target) {
        references.computeIfAbsent(target,k -> Collections.newSetFromMap(new IdentityHashMap<>()));
        if (owner != null && owner != target)
            references.computeIfAbsent(owner,k -> Collections.newSetFromMap(new IdentityHashMap<>())).add(target);
    }

    Map<String,List<String>> referenceIndex(Set<Decl> included) {
        var result=new TreeMap<String,List<String>>();
        references.forEach((owner,targets)->{
            if(included.contains(owner))result.put(canonicalName(owner),targets.stream()
                    .filter(included::contains).map(this::canonicalName).sorted().toList());
        });
        return result;
    }

    void restoreReferences(Map<String,List<String>> index) {
        index.forEach((name,targets)->{
            var owner=defs.get(name);
            referenced(null,owner);
            for(String target:targets)referenced(owner,defs.get(target));
        });
    }

    /** Follow resolved declarations; an identifier shadowed by a local does not refer to a module member. */
    Map<String,Decl> dependencies(Decl start, Set<String> allowed) {
        return dependencies(start,allowed,true);
    }

    Map<String,Decl> dependencies(Decl start,Set<String> allowed,boolean includeImplementations) {
        var result=new TreeMap<String,Decl>();
        var work=new ArrayDeque<Decl>();
        work.add(start);
        while(!work.isEmpty()) {
            Decl owner=work.removeFirst();
            if(result.putIfAbsent(canonicalName(owner),owner)!=null) continue;
            var names=visible(owner);
            if(includeImplementations && owner.kind().equals("component") && allowed.contains("impl")) {
                for(Decl candidate:names.values()) {
                    if (!Set.of("implementation","impl").contains(candidate.kind())) continue;
                    var scope = visible(candidate);
                    if (scope.get(candidate.returnType()) != owner) continue;
                    work.add(candidate);
                    if (candidate.kind().equals("implementation")) {
                        Decl implementation = scope.get(candidate.name());
                        if (implementation != null) work.add(implementation);
                    }
                }
            }
            if (references.containsKey(owner)) {
                for (Decl d : references.get(owner)) if (allowed.contains(d.kind())) work.add(d);
                continue;
            }
            // An implementation supplied only by the catalog can be selected before a separate check of its body.
            String reference=null;
            boolean dot=false;
            for(var token:Lexer.tokens(owner.span().file(),text(owner))) {
                if(token.kind()==Lexer.Kind.SPACE || token.kind()==Lexer.Kind.COMMENT || token.kind()==Lexer.Kind.NEWLINE)continue;
                if(token.kind()==Lexer.Kind.ID) {
                    if(!dot)reference=token.text();
                    else if(reference!=null)reference+="."+token.text();
                    if(reference!=null) {
                        Decl bound=names.get(reference);
                        if(bound!=null && allowed.contains(bound.kind()) && !result.containsKey(canonicalName(bound)))work.add(bound);
                    }
                } else if(!token.text().equals("."))reference=null;
                dot=token.text().equals(".");
            }
        }
        if(includeImplementations && allowed.contains("implementation")) {
            // A local implementation can target an imported contract. The registration is visible
            // to the caller of "using", even when the contract's own module cannot see it.
            var visited=new HashSet<String>();
            for(var owner:List.copyOf(result.values())) {
                if(!visited.add(owner.span().file()))continue;
                for(var registration:visible(owner).values()) {
                    if(!registration.kind().equals("implementation"))continue;
                    var scope=visible(registration);
                    var candidate=scope.get(registration.name());
                    var contract=scope.get(registration.returnType());
                    if(candidate!=null && contract!=null && result.containsKey(canonicalName(candidate))
                            && result.containsKey(canonicalName(contract)))
                        result.putIfAbsent(canonicalName(registration),registration);
                }
            }
        }
        return result;
    }

    String text(Node node) { return node.span().text(files.get(node.span().file())); }
    static SyntaxError error(Node n, String code, String detail) {
        return new SyntaxError(n.span(),code+": "+detail);
    }
    static String key(Expr e) {
        return switch (e) {
            case Name n -> n.name();
            case Member m -> key(m.target())+"."+m.name();
            case Generic g -> key(g.target());
            case Call c -> key(c.callee());
            default -> throw error(e,"EXPECTED_NAME","需要一个名称");
        };
    }
    static Source source(Node n, String path, String why) {
        Span s = n.span();
        return new Source(s.file(),s.line(),s.column(),s.start(),s.end(),path,why,List.of(path));
    }
    static String id(String type, String text) {
        return type+"-"+UUID.nameUUIDFromBytes(text.getBytes(StandardCharsets.UTF_8));
    }
    static String child(String prefix,String id) { return prefix.isEmpty()?id:prefix+"."+id; }
}
