package dev.rsl.lang;

import dev.rsl.lang.Ast.Call;
import dev.rsl.lang.Ast.Decl;
import dev.rsl.lang.Ast.Expr;
import java.util.*;
import java.util.function.Consumer;

/** One file's lexical imports and the declaration identities shared by this compilation. */
public final class ModuleScope extends AbstractMap<String,Decl> {
    private final Map<String,Decl> names;
    private final Map<String,String> imports;
    private final Map<Decl,String> identities;
    private final Map<String,Decl> declarations;
    private final Map<Expr,String> expressionTypes = new IdentityHashMap<>();
    private final Map<Call,CallType> callTypes = new IdentityHashMap<>();
    private final Map<Expr,CallType> callbackTypes = new IdentityHashMap<>();
    private final Map<Call,Decl> constructionTargets = new IdentityHashMap<>();
    private final Map<Ast.Block,Consumer<Map<String,Object>>> logicChecks = new IdentityHashMap<>();

    /** Type information in formal parameter order. An unresolved slot retains its position as null. */
    public record CallType(List<String> types, List<String> params, String result) {
        public CallType {
            types = Collections.unmodifiableList(new ArrayList<>(types));
            params = Collections.unmodifiableList(new ArrayList<>(params));
        }
    }

    public ModuleScope(Map<String,Decl> names, Map<String,String> imports,
                       Map<Decl,String> identities, Map<String,Decl> declarations) {
        this.names = Collections.unmodifiableMap(names);
        this.imports = Map.copyOf(imports);
        this.identities = identities;
        this.declarations = declarations;
    }

    @Override public Set<Entry<String,Decl>> entrySet() { return names.entrySet(); }
    @Override public Decl get(Object key) { return names.get(key); }
    @Override public boolean containsKey(Object key) { return names.containsKey(key); }

    public static String identity(Map<String,Decl> visible, Decl d) {
        return visible instanceof ModuleScope scope ? scope.identities.getOrDefault(d,d.name()) : d.name();
    }

    /** Only canonical internal names can cross the lexical boundary during generic substitution. */
    public static Decl declaration(Map<String,Decl> visible, String identity) {
        return identity.startsWith("$") && visible instanceof ModuleScope scope
                ? scope.declarations.get(identity) : visible.get(identity);
    }

    public static String module(Map<String,Decl> visible, String alias) {
        return visible instanceof ModuleScope scope ? scope.imports.get(alias) : null;
    }

    public static String builtin(Map<String,Decl> visible, String name) {
        int dot = name.indexOf('.');
        if (dot < 1 || !"std.math".equals(module(visible,name.substring(0,dot)))) return null;
        String member = name.substring(dot + 1);
        return switch (member) {
            case "floorDiv", "ceilDiv", "floorMod", "abs", "floor", "ceil", "trunc", "round", "min", "max" ->
                    "math." + member;
            default -> null;
        };
    }

    public static void type(Map<String,Decl> visible, Expr expr, String type) {
        if (visible instanceof ModuleScope scope) scope.expressionTypes.put(expr,type);
    }

    public static String type(Map<String,Decl> visible, Expr expr) {
        return visible instanceof ModuleScope scope ? scope.expressionTypes.get(expr) : null;
    }

    public static void call(Map<String,Decl> visible, Call site, CallType type) {
        if (visible instanceof ModuleScope scope) scope.callTypes.put(site,type);
    }

    public static CallType call(Map<String,Decl> visible, Call site) {
        return visible instanceof ModuleScope scope ? scope.callTypes.get(site) : null;
    }

    /** A named map/filter/fold callback has a reference at its use site, but no source Call node. */
    public static void callback(Map<String,Decl> visible, Expr reference, CallType type) {
        if (visible instanceof ModuleScope scope) scope.callbackTypes.put(reference,type);
    }
    public static CallType callback(Map<String,Decl> visible, Expr reference) {
        return visible instanceof ModuleScope scope ? scope.callbackTypes.get(reference) : null;
    }

    /** A component definition passed as an argument retains the static contract of its call site. */
    public static void target(Map<String,Decl> visible, Call site, Decl declaration) {
        if (visible instanceof ModuleScope scope) scope.constructionTargets.put(site,declaration);
    }

    public static Decl target(Map<String,Decl> visible, Call site) {
        return visible instanceof ModuleScope scope ? scope.constructionTargets.get(site) : null;
    }

    /** Checks belong to this compilation's AST. Actual component arguments are supplied afresh at each expansion. */
    public static void logic(Map<String,Decl> visible, Ast.Block block, Consumer<Map<String,Object>> check) {
        if (visible instanceof ModuleScope scope) scope.logicChecks.put(block,check);
    }

    void checkLogic(Ast.Block block, Map<String,Object> arguments) {
        var check=logicChecks.get(block);
        if (check!=null) check.accept(arguments);
    }
}
