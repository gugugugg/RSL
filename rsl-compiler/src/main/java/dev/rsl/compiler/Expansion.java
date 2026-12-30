package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.Aggregates;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.Cell;
import dev.rsl.core.Blueprint.Source;
import dev.rsl.core.Json;
import dev.rsl.core.Numbers;
import dev.rsl.core.Pos;
import dev.rsl.core.Semantics;
import dev.rsl.lang.*;
import dev.rsl.lang.Ast.*;
import dev.rsl.logic.ClockContracts;
import dev.rsl.logic.ContractRefinement;
import dev.rsl.logic.ImplSelector;
import dev.rsl.logic.LogicEquivalence;
import dev.rsl.logic.LogicModel;
import dev.rsl.logic.PortContracts;
import dev.rsl.logic.Synthesizer;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.*;
import dev.rsl.space.*;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Supplier;
import static dev.rsl.compiler.Sources.*;
import static dev.rsl.lang.Eval.pos;
import static dev.rsl.lang.Values.*;

final class Expansion {
    final Sources definitions;
    final TargetProfile profile;
    final String design;
    // Definitions identify templates. The root layout also binds evaluated arguments.
    String layoutDesign;
    LiteralLayout literals;
    Map<String,Object> rootArguments=Map.of();
    final List<JsonObject> instances = new ArrayList<>(), networks = new ArrayList<>(), placements = new ArrayList<>();
    final List<JsonObject> operations = new ArrayList<>();
    final Deque<JsonObject> activeIndices = new ArrayDeque<>();
    final ExpressionOrigins.Aggregates aggregateOrigins=new ExpressionOrigins.Aggregates();
    final DeferredPredicate.ValueFunctions functions=new DeferredPredicate.ValueFunctions();
    String implementationOwner, implementationPath;
    final Deque<String> stack = new ArrayDeque<>();
    final WorkBudget budget;
    final String defaultPolicy;
    final Map<String,String> dimensions = new LinkedHashMap<>();
    final List<JsonObject> links = new ArrayList<>();
    final JsonObject metadata = Json.obj("language","1.0","compiler","0.1.0","minecraft","26.4.1");
    final Set<String> unchecked = new LinkedHashSet<>();
    final Map<String,JsonObject> anchors = new LinkedHashMap<>();
    final List<Construction> constructed = new ArrayList<>();
    final Map<Construction,Location> locations = new IdentityHashMap<>();
    final Map<Construction,String> indexedNames = new IdentityHashMap<>();
    final InstanceGroups groups = new InstanceGroups();
    final Map<Decl,List<String>> publicParameters = new IdentityHashMap<>();
    final Map<Construction,List<Initialization>> initializations = new IdentityHashMap<>();
    final Map<Region,Set<Access>> regionHandles = new IdentityHashMap<>();

    Expansion(Sources definitions, TargetProfile profile, String design, WorkBudget budget,String policy) {
        if(!Set.of("strict","sameOnly","replace").contains(policy))throw new IllegalArgumentException("未知写入策略 "+policy);
        this.defaultPolicy=policy;
        this.budget=budget;
        this.definitions=definitions;
        this.profile=profile;
        this.design=design;
        metadata.add("obligations",new JsonArray());
    }

    private JsonArray records(String key) {
        if(!metadata.has(key))metadata.add(key,new JsonArray());
        return metadata.getAsJsonArray(key);
    }

    private void inheritContext(Expansion parent,Decl implementation,String path) {
        parent.functions.update(definitions,parent.metadata.getAsJsonArray("originChains"));
        functions.inherit(parent.functions);
        for(var instance:parent.instances)if(path.equals(instance.get("path").getAsString()) && instance.has("indices")) {
            for(var index:instance.getAsJsonArray("indices"))activeIndices.addLast(index.getAsJsonObject());
            break;
        }
        implementationOwner=definitions.name(implementation);
        implementationPath=path;
    }

    private void adopt(Expansion trial) {
        int offset=operations.size();
        if(trial.metadata.has("originChains"))for(var item:trial.metadata.getAsJsonArray("originChains")) {
            var row=item.getAsJsonObject();
            if(row.has("ordinal"))row.addProperty("ordinal",offset+row.get("ordinal").getAsInt());
        }
        for(var op:trial.operations) {
            op.addProperty("ordinal",operations.size());
            operations.add(op);
        }
    }
    record Address(String part, Pos pos) {}
    record PartPose(String destination,Transform transform,String mode,Pos anchor,Span site) {}
    record Piece(Frame frame, Transform transform, String part, Place placement,Map<String,PartPose> mapping) {
        Piece(Frame frame,Transform transform,String part,Place placement) {
            this(frame,transform,part,placement,Map.of());
        }
        Transform pose(String sourcePart) {
            var mapped=mapping.get(sourcePart);
            return mapped==null?transform:mapped.transform;
        }
        String destination(String sourcePart) {
            var mapped=mapping.get(sourcePart);
            return mapped==null?part:mapped.destination;
        }
        Piece moved(Transform pose) {
            if(mapping.isEmpty())return new Piece(frame,pose,part,placement);
            var shifted=new LinkedHashMap<String,PartPose>();
            mapping.forEach((name,p)->shifted.put(name,new PartPose(p.destination,pose,p.mode,p.anchor,p.site)));
            return new Piece(frame,pose,part,placement,shifted);
        }
    }
    record Arrangement(Pos pin,String relative,Pos offset,Region within,Region inside,int[] turns,
                               String dockFixed,String dockLocal,boolean deferred) {}
    record Orientation(String anchor,String up,String forward,String mirror,int rotate,boolean readonly) {}
    record Crossbar(int lanes,int pitch,int margin,int delayGt,Source source) {}
    private record Selection(Region cells,String owner) {}
    private record Material(String id, Map<String,String> state, Map<String,Source> sources,JsonObject data) {}
    record Contract(Decl declaration,Map<String,Object> arguments) {}
    /** A construction is one identity, even if its arguments match another instance exactly. */
    static final class Construction {
        final Decl definition;
        final Call call;
        final Map<String,Object> arguments;
        final Map<String,Source> origins;
        final String type;
        final Contract contract;
        Construction(Decl definition,Call call,Map<String,Object> arguments,Map<String,Source> origins,String type,Contract contract) {
            this.definition=definition; this.call=call; this.arguments=arguments; this.origins=origins; this.type=type;
            this.contract=contract;
        }
    }
    record Element(String frame,String name,String indices) {
        String qualified() { return child(frame,name); }
        String describe(String placement) { return placement.equals(qualified())?placement:placement+" ("+qualified()+")"; }
    }
    record Handle(Construction instance,boolean readonly,Element element) implements Eval.Handle {
        Handle(Construction instance,boolean readonly) { this(instance,readonly,null); }
        @Override public Decl declaration() { return instance.definition; }
        @Override public String type() { return instance.type; }
        @Override public Handle asReadonly() { return readonly?this:new Handle(instance,true,element); }
        @Override public boolean equals(Object obj) { return obj instanceof Handle h && h.instance==instance; }
        @Override public int hashCode() { return System.identityHashCode(instance); }
        @Override public String toString() {
            return (readonly?"readonly ":"")+type().replace("$local$","")+" @ "+instance.call.span().location();
        }
    }
    record Location(String path,Place placement,Element element) {
        String description() { return element==null?path:element.describe(path); }
    }
    private record Access(String owner,Handle handle,boolean readonly,String via,Region limit) {
        Access(String owner,Handle handle,boolean readonly) { this(owner,handle,readonly,null,null); }
    }
    record AreaView(Region area,String owner,boolean readonly,Expose declaration,String part,Transform ownerPose) {}
    private record Initialization(Stmt stmt,Map<String,Object> values,Map<String,Source> origins,String policy) {}

    private void checkPlacements() {
        for(var instance:constructed)if(!locations.containsKey(instance)) {
            String name=indexedNames.get(instance);
            throw error(instance.call,"UNPLACED",(name==null?"":name+" ")+instance.type.replace("$local$","")+
                    " 构造于 "+instance.call.span().location()+"，展开结束时仍未放置");
        }
        groups.check(h->locations.get(((Handle)h).instance).path);
    }

    Frame expand(Decl decl,Decl caller,List<Arg> actual,Map<String,Object> scope,
                      Map<String,Source> origins,List<String> typeArgs) {
        return expand(decl,caller,actual,scope,origins,typeArgs,Map.of());
    }

    Frame expand(Decl decl,Decl caller,List<Arg> actual,Map<String,Object> scope,
                      Map<String,Source> origins,List<String> typeArgs,Map<String,Source> testOrigins) {
        budget.spend(WorkBudget.Kind.PREPARATION,"expand "+definitions.name(decl));
        var root = new Frame(decl, "", Blueprint.MAIN);
        root.standaloneTest=caller.kind().equals("testbench");
        Span site=caller.target()!=null?caller.target().span():decl.span();
        var bound=root.evaluator(caller.span().file(),scope,testOrigins).bind(decl,actual,scope,typeArgs,site,null);
        var passed=root.argumentSources(decl,actual,"",caller==decl?"parameter":"test-target");
        new TreeMap<>(origins).forEach((name,origin)->{
            var use=passed.get(name);
            if(use!=null && !use.equals(origin))root.recordOrigin(origin,use,List.of(use));
        });
        passed.putAll(origins);
        rootArguments=Collections.unmodifiableMap(new LinkedHashMap<>(bound));
        root.run(bound,passed);
        checkPlacements();
        return root;
    }

    final class Frame {
        boolean standaloneTest;
        final Decl decl;
        final String path;
        String part;
        Eval eval;
        final Map<String,Object> vars = new LinkedHashMap<>();
        final Map<String,String> variableTypes = new HashMap<>();
        private record Outer(Map<String,Object> values,Map<String,String> types,Map<String,Source> sources) {}
        Outer outerScope;
        Set<String> locals = new HashSet<>();
        final Set<String> published = new HashSet<>(), readOnly = new HashSet<>();
        final Map<String,Handle> exportedInstances = new LinkedHashMap<>();
        final Map<String,Boolean> exportedReadOnly = new HashMap<>();
        final Map<String,AreaView> exportedAreas = new LinkedHashMap<>();
        final Map<String,Source> argSources = new LinkedHashMap<>();
        final ExpressionOrigins reads=new ExpressionOrigins(aggregateOrigins);
        final Map<String,Piece> pieces = new LinkedHashMap<>();
        Assembly assembly=new Assembly();
        final Map<String,Arrangement> arrangements = new LinkedHashMap<>();
        final Map<Address,String> inheritedCells = new HashMap<>();
        final Set<JsonObject> inheritedObjects = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<JsonObject> rankings = new ArrayList<>();
        final Map<Address,Source> probes = new LinkedHashMap<>();
        final Map<String,JsonObject> portDetails = new LinkedHashMap<>();
        private JsonObject currentOperation;
        private boolean literalCells;
        final Map<Address,Cell> cells = new LinkedHashMap<>();
        final Map<String,Blueprint.Port> ports = new LinkedHashMap<>();
        final Map<String,Port> contactSites = new LinkedHashMap<>();
        final Deque<String> iterations = new ArrayDeque<>();
        final Map<String,Blueprint.Port> internal = new LinkedHashMap<>();
        final Map<String,Pos> named = new LinkedHashMap<>();
        final List<JsonObject> blockEntities = new ArrayList<>(), entities = new ArrayList<>();
        final List<Connect> connect = new ArrayList<>();
        final List<Command> goals = new ArrayList<>();
        record Latency(String source,String destination,int limitGt,String part) {}
        final List<Latency> latencies = new ArrayList<>();
        final List<Runnable> offsetBindings = new ArrayList<>();
        record Exposure(Expose declaration,String source,String aggregate,Integer lane,boolean readonly) {}
        final Map<String,Exposure> expose = new LinkedHashMap<>();
        final Map<String,Region> occupied = new LinkedHashMap<>();
        final Map<String,Region> structural = new LinkedHashMap<>();
        final Map<String,Region> running = new LinkedHashMap<>();
        final Map<String,List<Pos>> wires = new LinkedHashMap<>();
        final List<JsonObject> edges = new ArrayList<>();
        final Map<String,Orientation> orientations = new LinkedHashMap<>();
        final List<Decl> alternatives = new ArrayList<>();
        Map<String,Object> circuitArgs;
        Synthesizer.Prepared program;
        Crossbar crossbar;
        boolean selecting,logic,unresolved;
        Decl implementation;
        Decl implementationScope;
        ImplSelector.Site site;
        Pos size, origin = Pos.ZERO, anchor = Pos.ZERO;
        boolean explicitOrigin;
        String writePolicy=defaultPolicy;
        String permittedOwner;
        String up="+Y", forward;
        boolean layout;
        Frame(Decl decl, String path, String part) {
            this.decl=decl; this.path=path; this.part=part;
            eval = evaluator(decl);
        }

        Eval evaluator(Decl context) {
            return evaluator(context.span().file());
        }

        Eval evaluator(String file) {
            return evaluator(file,vars,argSources);
        }

        Eval evaluator(String file,Map<String,Object> lexical,Map<String,Source> sources) {
            return new Eval(definitions.scopes.get(file),file,definitions::visible)
                    .constructors(this::construct).projections(this::project).regionDerived(this::deriveRegion)
                    .readonlyRegions(this::readonlyRegion)
                    .reads(reads.observer(lexical,sources,(expr,scope,result)->{
                        if(!constructed.isEmpty() && (expr instanceof ArrayLiteral || expr instanceof Call || expr instanceof Index))
                            groups.observe(result,expr);
                    }));
        }

        Handle construct(Decl definition,Call call,Map<String,Object> scope,boolean readonly) {
            String name=definitions.name(definition);
            if(stack.contains(name))throw error(call,"RECURSION",String.join(" -> ",stack)+" -> "+name);
            stack.addLast(name);
            try {
                var generics=call.callee() instanceof Generic g?g.types():List.<String>of();
                var atCall=evaluator(call.span().file());
                var target=ModuleScope.target(definitions.scopes.get(call.span().file()),call);
                if(target==null || !target.kind().equals("component"))target=definition;
                var sites=target==definition?null:new HashMap<String,Span>();
                var bound=atCall.bind(target,call.args(),scope,generics,call.span(),sites);
                var origins=argumentSources(target,call.args(),path,"argument");
                Contract contract=null;
                if(target!=definition) {
                    // Evaluate call arguments and defaults exactly once, against the promised interface.
                    contract=new Contract(target,bound);
                    var forwarded=new ArrayList<Arg>();
                    for(var param:target.params()) {
                        String key=param.name();
                        if(definition.params().stream().noneMatch(p->p.name().equals(key)))continue;
                        var site=sites.get(key);
                        if(!origins.containsKey(key))origins.put(key,defaultSource(param,origins));
                        forwarded.add(new Arg(key,new Name(key,site),site));
                    }
                    bound=atCall.bind(definition,forwarded,bound,generics,call.span(),null);
                }
                String identity=ModuleScope.identity(definitions.visible(definition),definition);
                var arguments=bound;
                var publicArgs=publicParameters.computeIfAbsent(definition,d->InstanceTypes.publicParameters(definitions,d)).stream()
                        .map(parameter->String.valueOf(arguments.get(parameter))).toList();
                String type="Instance<"+identity+(publicArgs.isEmpty()?"":"<"+String.join(",",publicArgs)+">")+">";
                var instance=new Construction(definition,call,bound,origins,type,contract);
                constructed.add(instance);
                return new Handle(instance,readonly);
            } finally { stack.removeLast(); }
        }

        Map<String,Source> argumentSources(Decl target,List<Arg> args,String owner,String reason) {
            var sources=new LinkedHashMap<String,Source>();
            for(int i=0;i<args.size();i++) {
                var arg=args.get(i);
                if(arg.name()==null && i>=target.params().size())throw error(arg,"ARGUMENTS",target.name());
                String name=arg.name()!=null?arg.name():target.params().get(i).name();
                sources.put(name,trace(arg.value(),child(owner,name),reason));
            }
            return sources;
        }

        Source defaultSource(Param param,Map<String,Source> preceding) {
            var use=source(param.defaultValue()==null?param:param.defaultValue(),child(path,param.name()),"default");
            if(!(param.defaultValue() instanceof Name ref) || !preceding.containsKey(ref.name()))return use;
            var input=preceding.get(ref.name());
            var chain=new ArrayList<>(input.chain());
            chain.add(use.path()+" @ "+ref.span().location());
            var effective=new Source(input.file(),input.line(),input.column(),input.start(),input.end(),input.path(),
                    "default-reference",chain);
            recordOrigin(effective,use,List.of(input));
            return effective;
        }

        Object argumentValue(Object value) {
            return switch(value) {
                case Decl def -> definitions.name(def);
                case Eval.ReadOnly ref -> "readonly "+definitions.name(ref.declaration());
                case Handle h -> Json.obj("type",h.type(),"definition",definitions.name(h.declaration()),
                        "readonly",h.readonly(),"construction",h.instance.call.span(),
                        "path",locations.containsKey(h.instance)?locations.get(h.instance).path:null);
                case Eval.Struct s -> Json.obj("type",s.type(),"fields",argumentValue(s.fields()));
                case Variant v -> Json.obj("tag",v.tag(),"items",argumentValue(v.items()));
                case Collection<?> items -> items.stream().map(this::argumentValue).toList();
                case Map<?,?> map -> {
                    var data=new LinkedHashMap<Object,Object>();
                    map.forEach((k,v)->data.put(argumentValue(k),argumentValue(v)));
                    yield data;
                }
                default -> value;
            };
        }

        JsonElement captured(Object v) {
            if(v instanceof Handle handle) {
                var location=locations.get(handle.instance);
                return Json.obj("type","Instance","readonly",handle.readonly,
                        "path",location==null?indexedNames.get(handle.instance):location.path);
            }
            if(v instanceof Region area) {
                var permissions=new JsonArray();
                for(var access:regionHandles.getOrDefault(area,Set.of())) {
                    var location=access.handle==null?null:locations.get(access.handle.instance);
                    permissions.add(Json.obj("owner",location==null?access.owner:location.path,
                            "readonly",access.readonly,"via",access.via,"limit",access.limit));
                }
                return Json.obj("region",area,"permissions",permissions);
            }
            var literal=JsonInput.freeze(v);
            return literal==null?Json.GSON.toJsonTree(argumentValue(v)):literal;
        }

        private JsonObject snapshot(Node statement,String reason) {
            var values=new JsonObject();
            var sources=new JsonObject();
            java.util.function.Consumer<Expr> capture=e->{
                if(!(e instanceof Name n) || !vars.containsKey(n.name()) || values.has(n.name()))return;
                var bound=vars.get(n.name());
                // An indexed operation records the actual target below. Copying all handles for each
                // lane would also freeze its siblings' unrelated implementation selections.
                if(bound instanceof List<?> list && !list.isEmpty() && list.getFirst() instanceof Handle
                        && (statement instanceof Place || statement instanceof Expose || statement instanceof Connect))
                    values.add(n.name(),Json.obj("type","Instance[]","length",list.size()));
                else values.add(n.name(),captured(bound));
                if(argSources.containsKey(n.name()))sources.add(n.name(),Json.GSON.toJsonTree(argSources.get(n.name())));
            };
            // Constructing a body and constraining its placement have different dependencies.
            if(statement instanceof Place placement && reason.equals("placement")) {
                ExpressionOrigins.operands(placement.at(),capture);
                new TreeMap<>(placement.options()).forEach((option,expression)->{
                    if(!option.equals("using"))ExpressionOrigins.operands(expression,capture);
                });
            } else ExpressionOrigins.operands(statement,capture);
            var row=Json.obj("path",path,"part",part,"source",source(statement,path,reason),
                    "indices",activeIndices,"text",definitions.text(statement),"policy",writePolicy);
            row.add("captures",values);
            if(!sources.isEmpty())row.add("captureOrigins",sources);
            if(permittedOwner!=null)row.addProperty("permittedOwner",permittedOwner);
            return row;
        }

        private JsonObject operation(Stmt statement) {
            String kind=switch(statement) {
                case Command c -> c.kind();
                case Block b -> b.kind();
                case Binding b -> b.kind();
                default -> statement.getClass().getSimpleName().toLowerCase(Locale.ROOT);
            };
            budget.spend(WorkBudget.Kind.PREPARATION,"expand "+path+" "+kind+" "+statement.span().location());
            var row=statement instanceof CellBatch b?
                    Json.obj("path",path,"part",part,"source",source(b,path,kind),"indices",activeIndices,
                            "text",IrState.pack(b.text()),"encoding","gzip-json","policy",writePolicy,"captures",new JsonObject()):
                    snapshot(statement,kind);
            row.addProperty("kind",kind);
            row.addProperty("ordinal",operations.size());
            row.addProperty("definition",definitions.name(decl));
            operations.add(row);
            return row;
        }

        private JsonObject obligation(Node statement,String kind,String rule) {
            var check=snapshot(statement,kind);
            String scope=implementationOwner!=null?"IMPLEMENTATION":
                    decl.kind().equals("component") || kind.equals("port") || kind.equals("timing")?"PUBLIC":"CALLER";
            check.addProperty("scope",scope);
            check.addProperty("operation",kind);
            check.addProperty("rule",rule);
            check.addProperty("status",rule.equals("STATIC")?"PASS":"UNKNOWN");
            check.addProperty("instance",path.isEmpty()?definitions.name(decl):path);
            check.addProperty("definition",definitions.name(decl));
            if(implementationOwner!=null) {
                check.addProperty("implementation",implementationOwner);
                check.addProperty("implementationPath",implementationPath);
            }
            var obligations=records("obligations");
            check.addProperty("id",id("requirement",check.toString()+"#"+obligations.size()));
            obligations.add(check);
            return check;
        }

        void registerContract(boolean selecting,boolean logic) {
            var instance=instances.getLast();
            var defaults=new JsonObject();
            for(var p:decl.params())if(p.defaultValue()!=null)
                defaults.add(p.name(),Json.GSON.toJsonTree(source(p.defaultValue(),child(path,p.name()),"default")));
            instance.add("defaults",defaults);
            instance.add("parameterDeclarations",EntryBinding.declarations(decl));
            instance.add("indices",Json.GSON.toJsonTree(activeIndices));
            instance.add("stack",Json.GSON.toJsonTree(stack));
            if(implementationOwner!=null)instance.addProperty("implementation",implementationOwner);
            if(selecting && !logic)contractStatements();
            if(!logic)registerTiming(decl.body());
        }

        private void registerTiming(List<Stmt> statements) {
            for(var stmt:statements)if(stmt instanceof Block b) {
                if(b.kind().equals("logic")) {
                    registerTiming(b.body());
                    if(b.body().stream().noneMatch(s->s instanceof Block section && section.kind().equals("timing"))) {
                        var check=obligation(b,"behavior","WORLD");
                        check.addProperty("observation","boundary");
                        check.addProperty("coverage","observedInputPlateaus");
                    }
                }
                if(b.kind().equals("timing")) {
                    var check=obligation(b,"timing","WORLD");
                    String clock=ClockContracts.clock(b);
                    check.addProperty("clock",child(path,clock));
                    check.addProperty("localClock",clock);
                    check.addProperty("observation","boundary");
                    check.add("windowGt",Json.GSON.toJsonTree(ClockContracts.timing(b,vars)));
                }
            }
        }

        /** A selected implementation supplies the physical body, while the interface still owns its requirements. */
        private boolean contractOnly;

        private void contractStatements() {
            contractOnly=true;
            try { statements(decl.body()); } finally { contractOnly=false; }
        }

        private boolean contractStatement(Stmt statement) {
            return statement instanceof Command c && Set.of("require","prefer","minimize","maximize").contains(c.kind())
                    || statement instanceof Anchor
                    || statement instanceof Binding b && Set.of("let","var","const").contains(b.kind())
                    || statement instanceof Assign a && a.target() instanceof Name n &&
                       (vars.containsKey(n.name()) || Set.of("contract","startup","up","forward","origin").contains(n.name()))
                    || statement instanceof Block b && Set.of("generate","weighted","pareto","requires").contains(b.kind())
                    || statement instanceof For || statement instanceof If;
        }

        void run(Eval callerEval,List<Arg> args,Map<String,Object> caller, Map<String,Source> passed,List<String> generics) {
            run(callerEval.bind(decl,args,caller,generics),passed);
        }

        void run(Map<String,Object> bound,Map<String,Source> passed) {
            String typeName = definitions.name(decl);
            if(stack.contains(typeName)) throw error(decl,"RECURSION",String.join(" -> ",stack)+" -> "+typeName);
            stack.addLast(typeName);
            try {
                vars.putAll(bound);
                vars.replaceAll((name,val)->indexed(val,name,""));
                locals.addAll(vars.keySet());
                for (Param p : decl.params()) {
                    ResourceValues.check(profile,p.type(),vars.get(p.name()),p);
                    if (passed.containsKey(p.name())) argSources.put(p.name(),passed.get(p.name()));
                    else argSources.put(p.name(),defaultSource(p,argSources));
                }
                var arguments = new LinkedHashMap<String,Object>();
                vars.forEach((name,value) -> arguments.put(name,argumentValue(value)));
                var instance=Json.obj("path",path,"definition",typeName,"kind",decl.kind(),"part",part,
                        "parameters",arguments,"origins",argSources,"definitionSpan",decl.span());
                instances.add(instance);
                logic=decl.body().stream().anyMatch(s->s instanceof Block b&&b.kind().equals("logic"));
                boolean unbound=decl.body().stream().map(this::portOf).anyMatch(p->p!=null && p.at()==null);
                // Fixed contact coordinates alone do not implement a component. Keep concrete
                // construction and its own defaults when a registered body is invoked directly.
                boolean interfaceOnly=!unbound && !logic && decl.kind().equals("component")
                        && decl.body().stream().anyMatch(s->portOf(s)!=null)
                        && decl.body().stream().allMatch(s->portOf(s)!=null ||
                        contractStatement(s) && !(s instanceof For || s instanceof If ||
                                s instanceof Block b && b.kind().equals("generate")))
                        && definitions.visible(decl).values().stream().anyMatch(this::implementsComponent);
                selecting=implementation!=null || (decl.kind().equals("component") && unbound) || interfaceOnly;
                registerContract(selecting,logic);
                if(logic)for(var stmt:decl.body())
                    if(stmt instanceof Block b && b.kind().equals("requires"))block(b);
                if(selecting || logic) {
                    if(logic) {
                        var plan=Synthesizer.plan(decl);
                        fixedConstruction=true;
                        try {
                            statements(plan.before());
                            circuitArgs=new LinkedHashMap<>(vars);
                            registerTiming(decl.body());
                            for(var item:plan.circuit().body())
                                if(item instanceof Block b && b.kind().equals("logic"))operation(b);
                            statements(plan.after());
                        } finally { fixedConstruction=false; }
                    }
                    for(var s:decl.body()) {
                        var p=portOf(s);
                        if(p==null)continue;
                        if(p.at()!=null && p.face()!=null && !logic) {
                            physicalPorts(p,s instanceof Block);
                            continue;
                        }
                        var type=PortContracts.portType(eval.resolveType(p.type(),vars),vars);
                        for(int i=0;i<type.width();i++)addPort(new Blueprint.Port(type.label(p.name(),i),
                                p.direction(),type.lane(),part,null,null,path,type.bundle()?type.name():null,
                                type.bundle()?i:null,s instanceof Block),p);
                    }
                    unresolved=true;
                } else {
                    statements(decl.kind().equals("impl")?decl.body().stream()
                            .filter(s->!(s instanceof Block b && b.kind().equals("timing"))).toList():decl.body());
                    unresolved|=layout;
                    expose.forEach((alias,e)->publish(alias,e,internal.get(e.source)));
                }
                offsetBindings.forEach(Runnable::run);
                offsetBindings.clear();
                assembly.complete(this);
                if(!unresolved)verifySharing();
                if(!exportedInstances.isEmpty()) {
                    var aliases=new JsonObject();
                    exportedInstances.forEach((alias,view)->{
                        var target=locations.get(view.instance());
                        aliases.add(alias,Json.obj("owner",target==null?null:target.path(),"readonly",view.readonly(),
                                "element",view.element(),"definition",definitions.name(view.declaration())));
                    });
                    instance.add("instanceAliases",aliases);
                }
                if(!published.isEmpty())instance.add("published",Json.GSON.toJsonTree(new TreeSet<>(published)));
                if(!readOnly.isEmpty())instance.add("readonly",Json.GSON.toJsonTree(new TreeSet<>(readOnly)));
                bounds();
            } finally { stack.removeLast(); }
        }

        /** Port aliases are resolved in the declaring frame. Position in the outer frame can still be unknown. */
        String endpoint(String name) {
            String alias=containingPiece(name);
            if(alias==null||name.equals(alias))throw error(decl,"UNKNOWN_OR_PRIVATE",name);
            var body=pieces.get(alias).frame;
            String member=name.substring(alias.length()+1);
            var forwarded=body.expose.get(member);
            if(forwarded!=null)return body.endpoint(forwarded.source);
            var p=body.ports.get(member);
            if(p==null)throw error(decl,"UNKNOWN_OR_PRIVATE",name);
            return p.pos()==null?body.path+"::"+member:p.part()+"/"+body.path+"::"+p.pos().key()+"/"+p.face();
        }

        void checkLogic(Map<String,String> drivers) {
            var specifications=new LinkedHashMap<Frame,Synthesizer.Prepared>();
            prepareLogic(drivers,specifications);
            var dependencies=FeedbackGraph.verify(this,records("obligations"),specifications);
            if(!specifications.isEmpty()) {
                var actual=FeedbackGraph.verify(this,records("obligations"),Map.of());
                FeedbackGraph.verifySelection(dependencies,actual);
                dependencies.addAll(actual);
                for(var entry:specifications.entrySet()) {
                    var frame=entry.getKey();
                    String proof;
                    try { proof=LogicEquivalence.check(entry.getValue(),frame.program,budget); }
                    catch(IllegalArgumentException ex) { throw new SyntaxError(frame.decl.span(),ex.getMessage()); }
                    records("providerProofs").add(Json.obj("instance",frame.path,"behaviorBasis",proof));
                }
            }
            metadata.add("logicDependencies",dependencies);
        }

        private void describeProgram(Decl specification,Synthesizer.Prepared program) {
            var model=LogicModel.describe(program,path);
            records("logicContracts").add(model);
            for(var value:records("obligations")) {
                var check=value.getAsJsonObject();
                if(!path.equals(check.get("path").getAsString())
                        || !(model.has("clock")?"timing":"behavior").equals(check.get("operation").getAsString())
                        || !Objects.equals(model.get("clock"),check.get("clock"))
                        || !definitions.name(specification).equals(check.get("definition").getAsString()))continue;
                for(String key:List.of("inputs","outputs"))check.add(key,model.get(key));
                check.add("model",model);
            }
        }

        private void prepareLogic(Map<String,String> drivers,Map<Frame,Synthesizer.Prepared> specifications) {
            for(var piece:pieces.values())piece.frame.prepareLogic(drivers,specifications);
            if(metadata.has("providerBindings"))for(var item:metadata.getAsJsonArray("providerBindings")) {
                var binding=item.getAsJsonObject();
                if(!path.equals(binding.get("path").getAsString()))continue;
                var spec=definitions.defs.get(binding.get("definition").getAsString());
                var args=new IrValues(Expansion.this).read(binding.getAsJsonObject("bindings"));
                var expected=Synthesizer.prepare(Synthesizer.plan(spec).circuit(),args,evaluator(spec));
                specifications.put(this,expected);
                describeProgram(spec,expected);
            }
            if(selecting) {
                collectImplementations();
                networks.add(Json.obj("instance",path,"interface",definitions.name(decl),"explicit",implementation!=null,
                        "options",alternatives.stream().map(definitions::name).toList(),"synthesis",logic,"source",decl.span()));
            }
            if(logic) {
                program=Synthesizer.prepare(Synthesizer.plan(decl).circuit(),circuitArgs,eval);
                var checked=IrState.CODEC.toJsonTree(program).getAsJsonObject();
                checked.addProperty("instance",path);
                checked.addProperty("kind","logic");
                networks.add(checked);
                describeProgram(decl,program);
            }
            for(var edge:edges) {
                String a=edge.get("from").getAsString(), b=edge.get("to").getAsString();
                try {
                    PortContracts.checkLogical(internal.get(a),internal.get(b),edge.get("explicitMapping").getAsBoolean(),
                            edge.has("using")?edge.get("using").getAsString():"auto");
                    String input=endpoint(b), output=endpoint(a);
                    if(output.equals(input))throw new IllegalArgumentException("PORT_LOOP "+a+" -> "+b);
                    String location=Json.GSON.fromJson(edge.get("source"),Span.class).location();
                    String old=drivers.putIfAbsent(input,child(path,a)+" ("+location+")");
                    if(old!=null)throw new IllegalArgumentException("MULTI_DRIVER "+old+" 和 "+child(path,a)+" 同时驱动 "+child(path,b));
                    edge.addProperty("sourcePin",output);
                    edge.addProperty("receiverPin",input);
                    if(edge.has("network")) {
                        var connection=networks.get(edge.get("network").getAsInt());
                        connection.addProperty("sourcePin",output);
                        connection.addProperty("receiverPin",input);
                    }
                } catch(IllegalArgumentException ex) {
                    throw new SyntaxError(Json.GSON.fromJson(edge.get("source"),Span.class),ex.getMessage());
                }
            }
        }

        // Only the axes matter during a nested search. An unfixed outer orientation is
        // represented by null, never by the child's temporary upright pose.
        private transient java.util.function.Function<String,Transform> installedPose=id->Transform.IDENTITY;

        private static boolean choosesAxes(Piece piece) {
            var options=piece.placement.options().keySet();
            return options.contains("rotations") || options.contains("dock") ||
                    piece.placement.mode().equals("auto") && Collections.disjoint(options,Set.of("up","forward","rotate","mirror"));
        }

        private java.util.function.Function<String,Transform> childPose(Piece piece) {
            if(choosesAxes(piece))return id->null;
            return local->{
                var parent=installedPose.apply(piece.destination(local));
                return parent==null?null:parent.compose(piece.pose(local));
            };
        }

        /** Finish a child first. Only the transforms depending on a late anchor need to be recalculated. */
        void lowerLayout() {
            stack.addLast(definitions.name(decl));
            try {
                if(unresolved && !entities.isEmpty()) { occupied.clear(); occupied.putAll(structural); }
                for(var entry:pieces.entrySet()) {
                    var piece=entry.getValue();
                    var body=piece.frame;
                    boolean pending=body.unresolved;
                    body.installedPose=childPose(piece);
                    body.lowerLayout();
                    if(!pending)continue;
                    String alias=entry.getKey();
                    var opt=arrangements.get(alias);
                    var request=orientations.get(alias);
                    if(piece.placement.mode().equals("parts")) {
                        projectPorts(alias,piece,request.readonly);
                        mergeFixed(alias,piece,null);
                        continue;
                    }
                    var pin=request.anchor==null?body.anchor:body.named.get(request.anchor);
                    if(pin==null)throw error(piece.placement,"ANCHOR",request.anchor);
                    Pos at=opt.offset;
                    if(opt.relative!=null) {
                        var parent=pieces.get(opt.relative);
                        at=parent.transform.at(arrangements.get(opt.relative).pin).add(parent.transform.vector(opt.offset));
                    }
                    var transform=orientation(body,piece.placement,request,pin,at);
                    piece=piece.moved(transform);
                    entry.setValue(piece);
                    arrangements.put(alias,new Arrangement(pin,opt.relative,opt.offset,opt.within,opt.inside,opt.turns,
                            opt.dockFixed,opt.dockLocal,opt.deferred));
                    for(var placement:placements)if(placement.has("instance") && placement.get("instance").getAsString().equals(body.path)) {
                        placement.add("anchor",Json.GSON.toJsonTree(pin));
                        placement.add("transform",Json.GSON.toJsonTree(transform));
                    }
                    projectPorts(alias,piece,request.readonly);
                    if(!opt.deferred)mergeFixed(alias,piece,opt.inside);
                }
                if(crossbar!=null) {
                    var cross=RouteBlueprint.array(crossbar.lanes,crossbar.pitch,crossbar.margin,crossbar.delayGt,
                            design,profile.id(),crossbar.source,budget);
                    ports.clear();
                    for(var c:cross.cells())put(c,false,decl);
                    for(var p:cross.ports())addPort(p,decl);
                    cross.metadata().entrySet().forEach(entry->metadata.add(entry.getKey(),entry.getValue()));
                } else if(logic || selecting) {
                    ports.clear();
                    if(selecting)selectImplementation(); else synthesize();
                } else if(unresolved) {
                    expose.keySet().forEach(ports::remove);
                    if(layout)arrange();
                    expose.forEach((alias,e)->publish(alias,e,internal.get(e.source)));
                }
                if(unresolved) {
                    unresolved=false;
                    bounds();
                }
                verifySharing();
                verifyContacts();
                registerPorts();
            } finally { stack.removeLast(); }
        }

        void bounds() {
                // A parent can patch a placed piston. Rebuild travel from the winning state,
                // so a previous facing no longer occupies space.
                running.clear();
                for(var cell:cells.values()) {
                    var sweep=SpatialRules.motionEnvelope(cell);
                    if(!sweep.isEmpty())running.merge(cell.part(),sweep,Region::union);
                }
                // Entity shapes remain upright. Carry only structural ranges across placements,
                // then compute new entity ranges from the continuous positions in this frame.
                if(!entities.isEmpty())structural.putAll(occupied);
                for(var obj:entities) {
                    String area=obj.get("part").getAsString();
                    occupy(area,SpatialRules.entityBounds(obj));
                    for(var key:List.of("travel","clearance"))if(obj.has(key))
                        running.merge(area,Json.GSON.fromJson(obj.get(key),Region.class),Region::union);
                }
                if(assembly.partitions.isEmpty())assembly.complete(this);
                for(var entry:assembly.partitions.entrySet()) {
                    var key=entry.getKey();
                    var section=entry.getValue();
                    var bound=occupied.getOrDefault(key,Region.EMPTY);
                    if(section.size!=null) {
                        Region fixed=Region.fixed(section.size,section.origin);
                        var outside=bound.subtract(fixed);
                        if(!outside.isEmpty())throw error(decl,"BOUNDS",path+" "+key+"/"+outside.min().key()+" outside "+section.size);
                        var strokes=running.getOrDefault(key,Region.EMPTY).subtract(fixed);
                        if(!strokes.isEmpty())throw error(decl,"MOTION_BOUNDS",path+" "+key+"/"+strokes.min().key()+" 超出运行边界 "+section.size);
                        occupied.put(key,fixed);
                        if(!entities.isEmpty())structural.put(key,fixed);
                    } else if(!unresolved && !bound.isEmpty()) {
                        Pos automatic=bound.min().scale(-1);
                        if(section.explicitOrigin && !automatic.equals(section.origin))
                            throw error(decl,"AUTO_ORIGIN",key+" 自动尺寸要求原点 "+automatic.key());
                        section.origin=automatic;
                        if(key.equals(part))origin=automatic;
                    }
                }
                anchors.put(path, Json.obj("default",anchor,"named",named,"up",up,"forward",forward));
        }

        Port portOf(Stmt stmt) {
            if(stmt instanceof Block b && b.kind().equals("readonly"))stmt=b.body().getFirst();
            return stmt instanceof Port p?p:null;
        }

        boolean fixedConstruction;
        Set<Address> circuitSites;

        void synthesize() {
            var plan=Synthesizer.plan(decl);
            if(program==null)throw new IllegalArgumentException("IR_MISSING 逻辑网络 "+path);
            Synthesizer.Alternatives candidates;
            try(var meter=budget.bind()) {
                candidates=Synthesizer.alternatives(plan.circuit(),circuitArgs,path.isEmpty()?decl.name():path,program,
                        site!=null || size!=null || !cells.isEmpty() || !plan.after().isEmpty() || !path.isEmpty());
            }
            var eligible=new ArrayList<ImplSelector.Option<Synthesizer.Template>>();
            var rejected=new LinkedHashMap<>(candidates.rejected());
            for(var item:candidates.templates().entrySet()) {
                var t=item.getValue();
                try {
                    var allowed=size==null?null:Region.fixed(size,origin);
                    var points=new ArrayList<Pos>();
                    for(var c:t.cells()) {
                        if(cells.containsKey(new Address(part,c.pos())))throw new IllegalArgumentException("CONFLICT "+c.pos().key());
                        if(allowed!=null && !allowed.contains(c.pos()))throw new IllegalArgumentException("BOUNDS "+c.pos().key());
                        points.add(c.pos());
                    }
                    var bounds=Region.of(points);
                    ImplSelector.fit(site,bounds,contactOrigin(this),up,forward);
                    var contacts=new LinkedHashMap<String,Blueprint.Port>();
                    for(var pin:t.ports())contacts.put(pin.name(),pin);
                    for(var port:program.ports().values()) {
                        if(port.at()==null && port.face()==null)continue;
                        var type=PortContracts.portType(port.type(),circuitArgs);
                        var required=port.at()==null?null:portPoints(port,type,select(port.at(),false));
                        for(int i=0;i<type.width();i++) {
                            var pin=contacts.get(type.label(port.name(),i));
                            if(required!=null && !required.get(i).equals(pin.pos()) || port.face()!=null &&
                                    !Pos.dir(String.valueOf(value(port.face()))).equals(Pos.dir(pin.face())))
                                throw new IllegalArgumentException("LOGIC_PORT "+pin.name()+" 接触格或接触面不符");
                        }
                    }
                    var pins=t.ports().stream().map(p->p.name()+"@"+p.pos().key()+p.face()).toList();
                    var shape=new ImplSelector.Shape(bounds.min(),bounds.max(),anchor,pins,List.of(),Map.of());
                    eligible.add(new ImplSelector.Option<>(item.getKey(),t,shape,t.cells().size()));
                } catch(IllegalArgumentException failure) { rejected.put(item.getKey(),failure.getMessage()); }
            }
            if(eligible.isEmpty())throw error(decl,"MISSING_IMPL",decl.name()+" "+rejected);
            ImplementationBacktrack.constrain(path+"#logic",decl,eligible);
            var decision=ImplSelector.choose(eligible);
            var template=decision.winner().value();
            template.logic().addProperty("implementation",decision.winner().name());
            template.logic().add("alternatives",Json.GSON.toJsonTree(decision.alternatives().stream()
                    .map(o->Json.obj("name",o.name(),"shape",o.shape(),"cells",o.cost())).toList()));
            template.logic().add("rejected",Json.GSON.toJsonTree(rejected));
            if(template.logic().has("origins")) {
                var index=template.logic().getAsJsonObject("origins");
                index.addProperty("instance",path);
                index.addProperty("partId",part);
            }
            records("logicTemplates").add(template.logic());
            if(!cells.isEmpty() || !plan.after().isEmpty())circuitSites=new HashSet<>();
            try { installCircuit(template); }
            finally { circuitSites=null; }
        }

        /** An omitted pulse width does not remove a selected physical receiver's minimum. */
        private void bindPulseWidths(JsonObject layout) {
            if(!Semantics.isV4() || !layout.has("clock"))return;
            for(var item:records("obligations")) {
                var check=item.getAsJsonObject();
                if(!"timing".equals(check.get("operation").getAsString()) ||
                        !path.equals(check.get("path").getAsString()) ||
                        !Objects.equals(check.get("localClock"),layout.get("clock")))continue;
                var window=check.getAsJsonObject("windowGt");
                var supplied=new JsonObject();
                for(String key:List.of("minHigh","minLow")) {
                    if(window.has(key))continue;
                    var bound=layout.has("estimatedRequiredGt") ?
                            layout.getAsJsonObject("estimatedRequiredGt").get(key):layout.get(key+"Gt");
                    if(bound!=null) {
                        window.add(key,bound);
                        supplied.add(key,bound);
                    }
                }
                if(!supplied.isEmpty())check.add("implementationPulseGt",supplied);
            }
        }

        void installCircuit(Synthesizer.Template t) {
            bindPulseWidths(t.logic());
            // A root template has a display name, but its fixed cells belong to the root frame.
            // Keep the display name in logic diagnostics and use one owner for mixed construction.
            for(var c:t.cells()) {
                requireSupported(c,decl);
                String owner=circuitSites==null?c.owner():path;
                var cell=new Cell(part,c.pos(),c.block(),blockState(c.block(),c.state(),owner,decl),owner,c.sources());
                if(circuitSites!=null)circuitSites.add(new Address(part,c.pos()));
                put(cell,false,decl);
            }
            for(var p:t.ports()) {
                addPort(new Blueprint.Port(p.name(),p.direction(),p.type(),part,p.pos(),p.face(),
                    circuitSites==null?p.owner():path,
                    p.aggregate(),p.lane(),p.readonly()),decl);
                var limits=t.logic().getAsJsonObject("minimumInputPower");
                if(limits!=null && limits.has(p.name()))
                    portDetails.get(p.name()).add("minimumPower",limits.get(p.name()));
            }
            networks.add(t.logic());
            metadata.add("logic",t.logic());
        }

        private record Evaluated(Expansion trial,Frame body,String proof) {}

        boolean implementsComponent(Decl candidate) {
            if(ImplSelector.matches(candidate,decl,definitions.name(decl),definitions.visible(candidate)))return true;
            if(implementationScope==null)return false;
            for(var registration:definitions.visible(implementationScope).values()) {
                if(!registration.kind().equals("implementation"))continue;
                var scope=definitions.visible(registration);
                if(ImplSelector.matches(registration,decl,definitions.name(decl),scope)
                        && ImplSelector.implementation(registration,scope)==candidate)return true;
            }
            return false;
        }

        void collectImplementations() {
            var candidates=new LinkedHashSet<Decl>();
            if(implementation!=null) {
                if(!implementsComponent(implementation))
                    throw error(implementation,"IMPL_INTERFACE",implementation.name()+" 不能实现 "+decl.name());
                candidates.add(implementation);
            } else {
                for(var def:definitions.visible(decl).values())if(implementsComponent(def))
                    candidates.add(ImplSelector.implementation(def,definitions.visible(def)));
                if(logic && candidates.isEmpty()) return;
                if(logic)candidates.add(decl);
            }
            alternatives.addAll(candidates);
        }

        private void bindImplementation(Frame body) {
            var args=new ArrayList<Arg>();
            for(var p:body.decl.params())if(vars.containsKey(p.name()))
                args.add(new Arg(p.name(),new Name(p.name(),p.span()),p.span()));
            body.run(body.evaluator(decl),args,vars,argSources,List.of());
            body.checkLogic(new LinkedHashMap<>());
        }

        /** A named implementation can supply behavior when the interface declares
         * only its pins and timing. Never speculate about a layout-dependent choice. */
        void previewProviders() {
            for(var child:pieces.values())child.frame.previewProviders();
            if(!selecting || implementation==null || program!=null ||
                    implementation.body().stream().noneMatch(t->t instanceof Block b && b.kind().equals("logic")))return;
            var trial=new Expansion(definitions,profile,design,budget,defaultPolicy);
            trial.inheritContext(Expansion.this,implementation,path);
            trial.dimensions.putAll(dimensions);
            trial.stack.addAll(stack);
            var body=trial.new Frame(implementation,path,part);
            bindImplementation(body);
            if(body.program==null || !body.pieces.isEmpty())
                throw error(implementation,"LOGIC_UNSUPPORTED","需要可独立预演的行为实现");
            ImplSelector.parameters(decl,vars,eval,body.decl,body.vars,body.eval);
            ImplSelector.timing(decl,vars,body.decl,body.vars);
            if(decl.body().stream().map(this::portOf).filter(Objects::nonNull).anyMatch(p->p.face()!=null))
                throw error(decl,"LOGIC_UNSUPPORTED","固定端口方向须经布局验证");
            ImplSelector.ports(decl,vars,body.ports,this::value,eval);
            for(var item:trial.records("logicContracts"))records("logicContracts").add(item);
        }

        /** A timing-only interface has no transition model of its own. Freeze the
         * selected implementation's behavior for the public receiver as well. Keep
         * the caller's windows, obligation IDs, source and scope intact. */
        private void freezeProvider(Frame body,JsonArray offered) {
            if(!Semantics.isV4() || program!=null || body.program==null)return;
            for(var item:records("obligations")) {
                var check=item.getAsJsonObject();
                if(check.has("model") || !"timing".equals(check.get("operation").getAsString()) ||
                        !path.equals(check.get("path").getAsString()) ||
                        !definitions.name(decl).equals(check.get("definition").getAsString()))continue;
                for(var source:offered) {
                    var rule=source.getAsJsonObject();
                    if(!rule.has("model") || !Objects.equals(rule.get("clock"),check.get("clock")) ||
                            !Objects.equals(rule.get("path"),check.get("path")) ||
                            !Objects.equals(rule.get("operation"),check.get("operation")) ||
                            !definitions.name(body.decl).equals(rule.get("definition").getAsString()))continue;
                    for(String key:List.of("model","inputs","outputs"))check.add(key,rule.get(key));
                    check.add("behaviorProvider",rule.get("definition"));
                    break;
                }
            }
        }

        void selectImplementation() {
            if(logic && alternatives.isEmpty()) { synthesize(); return; }
            var eligible=new ArrayList<ImplSelector.Option<Evaluated>>();
            var rejected=new LinkedHashMap<String,String>();
            for(var d:alternatives) {
                String name=definitions.name(d);
                try {
                    var env=ImplSelector.environment(d,profile,dimensions.getOrDefault(part,"minecraft:overworld"),implementation!=null);
                    // Compile in isolation. A rejected alternative must not leak blocks, pins, constraints or IR.
                    var trial=new Expansion(definitions,profile,design,budget,defaultPolicy);
                    trial.stack.addAll(stack);
                    trial.inheritContext(Expansion.this,d,path);
                    trial.dimensions.putAll(dimensions);
                    trial.locations.putAll(locations);
                    initializations.forEach((handle,items)->trial.initializations.put(handle,new ArrayList<>(items)));
                    trial.regionHandles.putAll(regionHandles);
                    var body=trial.new Frame(d,path,part);
                    if(d==decl) {
                        body.vars.putAll(vars);
                        body.named.putAll(named);
                        body.anchor=anchor;
                        body.origin=origin;
                        body.size=size;
                        body.up=up;
                        body.forward=forward;
                        body.site=site;
                        body.circuitArgs=circuitArgs;
                        body.program=program;
                        body.synthesize();
                        body.bounds();
                        body.registerPorts();
                    } else {
                        bindImplementation(body);
                        body.installedPose=installedPose;
                        body.lowerLayout();
                    }
                    trial.checkPlacements();
                    if(implementation==null && d!=decl) {
                        for(var dependency:trial.records("obligations")) {
                            var check=dependency.getAsJsonObject();
                            if("installation".equals(AssemblyIndex.text(check,"operation")))
                                throw error(d,"IMPL_EXPLICIT",name+" 有安装依赖，需 using 指定 "+check.get("text"));
                        }
                    }
                    var bounds=body.occupied.get(part);
                    if(bounds==null || body.cells.isEmpty())throw error(d,"IMPL_EMPTY",name);
                    for(var address:cells.keySet())if(body.cells.containsKey(address)) {
                        var source=cells.get(address).origin();
                        String where=source==null?path:source.file()+":"+source.line()+":"+source.column();
                        throw error(d,"CONFLICT",name+" 覆盖固定格 "+address.part+"/"+address.pos.key()+" "+where);
                    }
                    bounds=bounds.union(occupied.getOrDefault(part,Region.EMPTY));
                    checkInterface(body);
                    if(d!=decl)ContractRefinement.check(path,records("obligations"),trial.records("obligations"));
                    FeedbackGraph.verifySelection(metadata.getAsJsonArray("logicDependencies"),
                            trial.metadata.getAsJsonArray("logicDependencies"));
                    String proof=LogicEquivalence.check(program,body.program,budget);
                    var timing=ImplSelector.timing(decl,vars,d,body.vars);
                    ImplSelector.fit(site,bounds,contactOrigin(body),body.up,body.forward);
                    var contacts=body.ports.values().stream().map(p->p.name()+"@"+p.pos().key()+p.face()).toList();
                    var shape=new ImplSelector.Shape(bounds.min(),bounds.max(),body.anchor,contacts,env,timing);
                    eligible.add(new ImplSelector.Option<>(name,new Evaluated(trial,body,proof),shape,body.cells.size()));
                } catch(IllegalArgumentException ex) { rejected.put(name,ex.getMessage()); }
            }
            if(eligible.isEmpty())throw error(decl,"MISSING_IMPL",decl.name()+" "+rejected);
            ImplementationBacktrack.constrain(path,decl,eligible);
            var decision=ImplSelector.choose(eligible);
            var winner=decision.winner();
            var trial=winner.value().trial();
            var body=winner.value().body();
            freezeProvider(body,trial.records("obligations"));
            locations.putAll(trial.locations);
            trial.indexedNames.forEach(indexedNames::putIfAbsent);
            groups.addAll(trial.groups);
            initializations.putAll(trial.initializations);
            constructed.addAll(trial.constructed);
            regionHandles.putAll(trial.regionHandles);
            cells.putAll(body.cells);ports.putAll(body.ports);
            for(var entry:body.portDetails.entrySet())if(entry.getValue().has("minimumPower") && portDetails.containsKey(entry.getKey()))
                portDetails.get(entry.getKey()).add("minimumPower",entry.getValue().get("minimumPower"));
            body.occupied.forEach(this::occupy);
            assembly.poses.putAll(body.assembly.poses);
            assembly.coOwners.putAll(body.assembly.coOwners);
            body.running.forEach((part,area)->running.merge(part,area,Region::union));
            pieces.putAll(body.pieces);named.putAll(body.named);arrangements.putAll(body.arrangements);
            blockEntities.addAll(body.blockEntities);entities.addAll(body.entities);
            size=body.size;origin=body.origin;anchor=body.anchor;forward=body.forward;up=body.up;
            instances.addAll(trial.instances);placements.addAll(trial.placements);networks.addAll(trial.networks);
            adopt(trial);
            anchors.putAll(trial.anchors);links.addAll(trial.links);unchecked.addAll(trial.unchecked);
            trial.metadata.entrySet().forEach(entry->{
                var key=entry.getKey();var value=entry.getValue();
                if(value.isJsonArray() && metadata.has(key))metadata.getAsJsonArray(key).addAll(value.getAsJsonArray());
                else metadata.add(key,value);
            });
            var alternatives=decision.alternatives().stream().map(o->Json.obj(
                    "name",o.name(),"shape",o.shape(),"cells",o.cost(),"behaviorBasis",o.value().proof())).toList();
            var selection=Json.obj("instance",path,"interface",decl.name(),"using",winner.name(),
                    "explicit",implementation!=null,"alternatives",alternatives,"rejected",rejected,
                    "behaviorBasis",winner.value().proof());
            networks.add(selection);
            if(!metadata.has("implementations"))metadata.add("implementations",new JsonArray());
            metadata.getAsJsonArray("implementations").add(selection);
        }

        void statements(List<Stmt> list) {
            for(var s:list) {
                if(contractOnly && !contractStatement(s))continue;
                var previous=currentOperation;
                try {
                    var step=currentOperation=operation(s);
                    if(fixedConstruction)Synthesizer.checkFixed(s);
                    if(initialize(s)) {
                        step.addProperty("deferredInitialization",true);
                        continue;
                    }
                    switch (s) {
                        case Assign a -> assign(a);
                        case CellBatch b -> {
                            step.addProperty("cellStart",cells.size());
                            var prior=literals==null?null:literals.reuse(step,budget);
                            if(prior!=null) {
                                assembly.ordinary(part,b);
                                for(var cell:prior) {
                                    checkWrite(cell,false,b);
                                    commitCell(cell,false);
                                }
                                step.addProperty("cellCount",prior.size());
                                literals.record(step,true);
                                continue;
                            }
                            var assignments=b.assignments();
                            step.addProperty("assignments",assignments.size());
                            budget.spend(WorkBudget.Kind.PREPARATION,assignments.size()-1,"expand "+path+" "+b.span().location());
                            currentOperation=null;
                            // A literal has no variable, loop or function dependencies. Its complete
                            // origin is already present in the cell's per-property source table.
                            var previousEval=eval;
                            try {
                                literalCells=true;
                                String file=b.span().file();
                                eval=new Eval(definitions.scopes.get(file),file,definitions::visible);
                                for(var a:assignments)assign(a);
                            } finally { eval=previousEval;literalCells=false; }
                            step.addProperty("cellCount",cells.size()-step.get("cellStart").getAsInt());
                            if(literals!=null)literals.record(step,false);
                        }
                        case Anchor a -> {
                            var p=pos(value(a.value()));
                            if(named.putIfAbsent(a.name(),p)!=null) throw error(a,"DUPLICATE",a.name());
                            assembly.ordinary(part,a);
                            assembly.local(part).declareAnchor(a,p);
                            if(a.isDefault()) anchor=p;
                        }
                        case Place p -> place(p,"private");
                        case Port p -> physicalPorts(p,false);
                        case Expose e -> expose(e);
                        case Connect c -> connection(c);
                        case Binding b -> bind(b,false);
                        case For f -> {
                            Object iteration=value(f.iterable());
                            if(iteration instanceof Map<?,?> map)iteration=map.keySet();
                            if(!(iteration instanceof Iterable<?> each)) throw error(f,"ITERABLE","需要有限集合");
                            int i=0;
                            for(var item:each) {
                                budget.spend(WorkBudget.Kind.PREPARATION,"iterate "+f.name()+" in "+path);
                                var declaration=source(f,path,"iteration");
                                var origin=reads.loopSource(f,i,declaration,
                                        actual->trace(actual,child(path,f.name()),"iteration"));
                                activeIndices.addLast(Json.obj("path",path,"name",f.name(),"ordinal",i,
                                        "value",captured(item),"source",declaration));
                                if(origin!=declaration)activeIndices.getLast().add("itemSource",Json.GSON.toJsonTree(origin));
                                iterations.addLast("["+(item instanceof Number?item:i)+"]");
                                try { scoped(f.body(),f.name(),item); }
                                finally { iterations.removeLast(); activeIndices.removeLast(); }
                                i++;
                            }
                        }
                        case If i -> scoped(bool(value(i.condition()))?i.thenBody():i.elseBody(),null,null);
                        case Block b -> block(b);
                        case Command c -> command(c);
                        case Part p -> partition(p);
                        default -> throw error(s,"PHASE","该语句不属于机器生成阶段");
                    }
                } catch(SyntaxError | WorkBudget.Stop err) { throw err; }
                catch(RuntimeException err) { throw error(s,"EXPAND",path+" "+err.getMessage()); }
                finally { currentOperation=previous; }
            }
        }

        void partition(Part declaration) {
            String dim=String.valueOf(value(declaration.dimension()));
            if(dim.equals("minecraft:nether"))dim="minecraft:the_nether";
            if(dim.equals("minecraft:end"))dim="minecraft:the_end";
            if(!profile.dimensions().contains(dim))throw error(declaration,"DIMENSION",dim);
            var spec=assembly.declare(declaration.name(),dim,declaration);
            String previous=part, oldUp=up, oldForward=forward, oldPolicy=writePolicy;
            Pos oldSize=size, oldOrigin=origin, oldAnchor=anchor;
            boolean oldExplicit=explicitOrigin;
            var oldNames=new LinkedHashMap<>(named);
            named.clear();
            assembly.insidePart=true;
            part=declaration.name();
            if(path.isEmpty())dimensions.put(part,dim);
            origin=anchor=Pos.ZERO;
            size=null; explicitOrigin=false; up="+Y"; forward=null;
            try {
                scoped(declaration.body(),null,null);
                spec.complete(this);
            } finally {
                assembly.insidePart=false;
                part=previous; up=oldUp; forward=oldForward; writePolicy=oldPolicy;
                size=oldSize; origin=oldOrigin; anchor=oldAnchor; explicitOrigin=oldExplicit;
                named.clear(); named.putAll(oldNames);
            }
        }

        void scoped(List<Stmt> body,String index,Object item) {
            var saved=new LinkedHashMap<>(vars);
            var types=new HashMap<>(variableTypes);
            var sources=new LinkedHashMap<>(argSources);
            var outer=locals;
            var enclosing=outerScope;
            outerScope=new Outer(saved,types,sources);
            locals=new HashSet<>();
            if(index!=null) {
                vars.put(index,item);
                variableTypes.remove(index);
                var current=activeIndices.getLast();
                argSources.put(index,Json.GSON.fromJson(current.get(current.has("itemSource")?"itemSource":"source"),Source.class));
                locals.add(index);
            }
            try { statements(body); }
            finally {
                for(String key:types.keySet())if(!locals.contains(key)) {
                    saved.put(key,vars.get(key));
                    if(argSources.containsKey(key))sources.put(key,argSources.get(key));
                    else sources.remove(key);
                }
                vars.clear(); vars.putAll(saved);
                variableTypes.clear(); variableTypes.putAll(types);
                argSources.clear(); argSources.putAll(sources);
                locals=outer;
                outerScope=enclosing;
            }
        }

        void declare(String name,Node where) {
            if(!locals.add(name))throw error(where,"DUPLICATE",name);
            // An assignment before a shadowing declaration still writes the enclosing variable.
            if(outerScope!=null && outerScope.types.containsKey(name)) {
                outerScope.values.put(name,vars.get(name));
                if(argSources.containsKey(name))outerScope.sources.put(name,argSources.get(name));
                else outerScope.sources.remove(name);
            }
            variableTypes.remove(name);
        }

        Object value(Expr e) { return eval.eval(e,vars); }

        // The index belongs to a reference within a value, not to the construction.
        // Thus a slice keeps its original indices and repeated references stay distinguishable.
        Object indexed(Object value,String name,String indices) {
            if(value instanceof Handle h && !indices.isEmpty() && h.element==null) {
                var slot=new Element(path,name,indices);
                indexedNames.putIfAbsent(h.instance,slot.qualified());
                return new Handle(h.instance,h.readonly,slot);
            }
            if(value instanceof List<?> items && containsReference(items)) {
                var positions=new ArrayList<Object>(items.size());
                for(int i=0;i<items.size();i++) {
                    String subscript="["+i+"]";
                    positions.add(indexed(items.get(i),name+subscript,indices+subscript));
                }
                return items instanceof Aggregates.Typed typed?new Aggregates.Sequence(typed.type(),positions):List.copyOf(positions);
            }
            if(value instanceof Eval.Struct record && containsReference(record)) {
                var fields=new LinkedHashMap<String,Object>();
                record.fields().forEach((key,val)->fields.put(key,indexed(val,name+"."+key,indices)));
                return new Eval.Struct(record.type(),fields);
            }
            return value;
        }

        private Index asIndex(Expr e) {
            if(e instanceof Index index)return index;
            if(e instanceof Call c && c.callee() instanceof Member m && m.name().equals("at"))
                return new Index(m.target(),c.args().stream().map(Arg::value).toList(),c.span());
            return null;
        }

        // A plain data path may end at a handle, including one nested in a record or collection.
        // Do not evaluate arbitrary calls while deciding whether an expression is a spatial access.
        private Object stored(Expr e,Map<String,Object> scope) {
            if(e instanceof Name n)return scope.get(n.name());
            if(e instanceof Member m) {
                Object receiver=stored(m.target(),scope);
                if(receiver instanceof Eval.Struct record)return record.fields().get(m.name());
                if(receiver instanceof Map<?,?> map)return map.get(m.name());
                if(receiver instanceof Handle h && locations.containsKey(h.instance)) {
                    var host=resolvePiece(relative(locations.get(h.instance).path,m),m,false,false);
                    var child=host==null?null:host.frame.exportedInstances.get(m.name());
                    if(child!=null)return h.readonly || readOnlyOwner(host.frame.path)?child.asReadonly():child;
                }
            }
            if(e instanceof Index i) {
                Object obj=stored(i.target(),scope);
                if(!(obj instanceof List<?> || obj instanceof Map<?,?>))return null;
                if(!containsReference(obj))return null;
                for(var index:i.indices()) {
                    Object key=eval.eval(index,scope);
                    if(obj instanceof Map<?,?> map)obj=map.get(mapKey(map,key));
                    else if(obj instanceof List<?> list && !(key instanceof Eval.Range)) {
                        int k=integer(key);
                        if(k<0 || k>=list.size())throw error(index,"INDEX",k+" 越界，长度 "+list.size());
                        obj=list.get(k);
                    } else return null;
                }
                return obj;
            }
            return null;
        }

        private boolean containsReference(Object value) {
            return switch(value) {
                case Handle ignored -> true;
                case Region ignored -> true;
                case Eval.Struct s -> s.fields().values().stream().anyMatch(this::containsReference);
                case Map<?,?> m -> m.values().stream().anyMatch(this::containsReference);
                case List<?> list -> list.stream().anyMatch(this::containsReference);
                default -> false;
            };
        }

        private String relative(String owner,Node where) {
            if(path.isEmpty())return owner;
            if(!owner.startsWith(path+"."))throw error(where,"UNKNOWN_OR_PRIVATE",owner+" 不属于 "+path);
            return owner.substring(path.length()+1);
        }

        String ref(Expr e) { return ref(e,vars,false); }

        private String placed(Handle h,Expr e,boolean writing) {
            if(writing && h.readonly)throw error(e,"READONLY",h.toString());
            var location=locations.get(h.instance);
            if(location==null)throw error(e,"UNPLACED",h+" 尚未放置");
            String name=relative(location.path,e);
            if(resolvePiece(name,e,writing,false)==null)throw error(e,"UNKNOWN_OR_PRIVATE",name);
            return name;
        }

        // Resolve an indexed handle in its declaring iteration. Its placement name may come later.
        Supplier<String> portPath(Expr e) {
            if(stored(e,vars) instanceof Handle h)return ()->placed(h,e,false);
            if(e instanceof Member m) {
                var parent=portPath(m.target());
                return ()->parent.get()+"."+m.name();
            }
            String name=ref(e);
            return ()->name;
        }

        String ref(Expr e,Map<String,Object> scope,boolean writing) {
            if(stored(e,scope) instanceof Handle h)return placed(h,e,writing);
            return switch(e) {
                case Name n -> n.name();
                case Member m -> ref(m.target(),scope,writing)+"."+m.name();
                case Index i -> ref(i.target(),scope,writing)+suffix(i,scope);
                default -> throw error(e,"REFERENCE",definitions.text(e));
            };
        }

        String rawRef(Expr e,Map<String,Object> scope) {
            return switch(e) {
                case Name n -> n.name();
                case Member m -> rawRef(m.target(),scope)+"."+m.name();
                case Index i -> rawRef(i.target(),scope)+suffix(i,scope);
                case Call c -> key(c);
                default -> throw error(e,"REFERENCE",definitions.text(e));
            };
        }

        private String suffix(Index i,Map<String,Object> scope) {
            return "["+String.join(",",i.indices().stream().map(x->String.valueOf(eval.eval(x,scope))).toList())+"]";
        }

        boolean instanceTarget(Expr e,Map<String,Object> scope) {
            if(!(e instanceof Name || e instanceof Member || e instanceof Index))return false;
            Object value=stored(e,scope);
            if(value!=null)return value instanceof Handle;
            if(e instanceof Name n)return pieces.containsKey(n.name()) && pieces.get(n.name()).frame.decl==decl;
            if(e instanceof Member m && instanceTarget(m.target(),scope))
                return resolvePiece(ref(e,scope,false),e,false,false)!=null;
            return false;
        }

        boolean isCellIndex(Index index) { return isCellIndex(index,vars); }
        boolean isCellIndex(Index index,Map<String,Object> scope) {
            return index.target() instanceof Name n && n.name().equals("self") || instanceTarget(index.target(),scope);
        }

        Object project(Expr e,Map<String,Object> scope) {
            var index=asIndex(e);
            if(index!=null && isCellIndex(index,scope)) {
                if(stored(index.target(),scope) instanceof Handle h && !locations.containsKey(h.instance)) {
                    checkOpen(h.declaration(),index);
                    var area=indices(index.indices(),scope);
                    regionHandles.put(area,Set.of(new Access(null,h,h.readonly)));
                    return area;
                }
                var selected=selectIndex(index,false,scope);
                if(!selected.owner().equals(path)) {
                    boolean readonly=readonlyPath(index.target(),scope) || readOnlyOwner(selected.owner());
                    if(regionHandles.containsKey(selected.cells())) {
                        if(readonly)return readonlyRegion(selected.cells());
                    } else regionHandles.put(selected.cells(),Set.of(new Access(selected.owner(),null,readonly)));
                }
                return selected.cells();
            }
            if(e instanceof Member m && m.name().equals("size") && instanceTarget(m.target(),scope)) {
                Piece p=resolvePiece(ref(m.target(),scope,false),m,false,false);
                if(p.mapping.size()>1)throw error(m,"EARLY_SIZE","多分区体没有单一尺寸");
                Region r=p.frame.occupied.get(p.mapping.isEmpty()?p.part:p.mapping.keySet().iterator().next());
                if(r==null || !"fixed".equals(p.placement.mode()) || p.placement.options().containsKey("dock")
                        || p.placement.options().containsKey("rotations"))throw error(m,"EARLY_SIZE","尺寸在布局后才确定");
                return r.max().sub(r.min()).add(1,1,1);
            }
            if(e instanceof Member m && stored(m.target(),scope) instanceof Handle h && locations.containsKey(h.instance)) {
                var host=resolvePiece(relative(locations.get(h.instance).path,m),m,false,false);
                if(host==null)return null;
                if(host.frame.exportedInstances.containsKey(m.name()))return stored(m,scope);
                var view=host.frame.exportedAreas.get(m.name());
                if(view!=null) {
                    String destination=host.destination(view.part);
                    if(!destination.equals(part))throw error(m,"CROSS_PART",m.name()+" 不属于当前分区 "+part);
                    Region area=host.frame.resolvedArea(view).transform(host.pose(view.part));
                    boolean readonly=h.readonly || view.readonly || readOnlyOwner(host.frame.path);
                    regionHandles.put(area,Set.of(new Access(view.owner,null,readonly,host.frame.path,area)));
                    return area;
                }
                var pin=host.frame.named.get(m.name());
                if(pin!=null)return host.transform.at(pin);
            }
            return null;
        }

        boolean readonlyPath(Expr expr,Map<String,Object> scope) {
            var value=stored(expr,scope);
            if(value instanceof Handle h && h.readonly)return true;
            if(value instanceof Region r && regionHandles.getOrDefault(r,Set.of()).stream().anyMatch(Access::readonly))return true;
            if(expr instanceof Member m)return readonlyPath(m.target(),scope);
            if(expr instanceof Index i)return readonlyPath(i.target(),scope);
            return false;
        }

        void deriveRegion(Region result,Region receiver,Object other) {
            var access=new LinkedHashSet<>(regionHandles.getOrDefault(receiver,Set.of()));
            if(other instanceof Region r)access.addAll(regionHandles.getOrDefault(r,Set.of()));
            if(!access.isEmpty() && !result.isEmpty())regionHandles.put(result,Set.copyOf(access));
        }

        Region readonlyRegion(Region region) {
            var view=region.transform(Transform.IDENTITY);
            var access=new LinkedHashSet<Access>();
            for(var previous:regionHandles.getOrDefault(region,Set.of()))
                access.add(new Access(previous.owner,previous.handle,true,previous.via,previous.limit));
            if(access.isEmpty())access.add(new Access(path,null,true));
            regionHandles.put(view,Set.copyOf(access));
            return view;
        }

        Region indices(List<Expr> indices,Map<String,Object> scope) {
            if(indices.size()==1) {
                Object obj=eval.eval(indices.getFirst(),scope);
                if(obj instanceof Region region)return region;
                Pos p=pos(obj);
                return Region.box(p,p);
            }
            if(indices.size()!=3)throw new IllegalArgumentException("需要 x,y,z 三个下标或单一位置");
            var axes=new Object[3];
            int[] first=new int[3],last=new int[3];
            boolean box=true,empty=false;
            for(int axis=0;axis<3;axis++) {
                var key=indices.get(axis);
                Object i=axes[axis]=eval.eval(key,scope);
                if(i instanceof Eval.Range range) {
                    if(range.time())throw error(key,"INDEX","不能用时间范围选择格位");
                    if(range.progression().isEmpty()) { empty=true; continue; }
                    box&=Math.abs(range.step())==1;
                    first[axis]=range.lo();
                    last[axis]=range.inclusive()?range.hi():range.hi()-Integer.signum(range.step());
                } else first[axis]=last[axis]=integer(i);
            }
            if(empty)return Region.EMPTY;
            if(box)return Region.box(new Pos(first[0],first[1],first[2]),new Pos(last[0],last[1],last[2]));
            // Region.grid materializes a box for each combination of disjoint runs before any writes.
            var boxes=BigInteger.ONE;
            for(var axis:axes)if(axis instanceof Eval.Range range && Math.abs((long)range.step())!=1)
                boxes=boxes.multiply(range.progression().length());
            budget.spend(WorkBudget.Kind.REGION,boxes.min(BigInteger.valueOf(Long.MAX_VALUE)).longValueExact(),
                    "select sparse grid "+path);
            var lists=new ArrayList<List<Integer>>();
            for(var axis:axes) {
                if(axis instanceof Eval.Range range) {
                    var list=new ArrayList<Integer>();
                    for(var n:range.progression()) {
                        budget.spend(WorkBudget.Kind.REGION,"select grid axis "+path);
                        list.add(integer(n));
                    }
                    lists.add(list);
                } else lists.add(List.of(integer(axis)));
            }
            return Region.grid(lists.get(0),lists.get(1),lists.get(2));
        }
        String containingPiece(String name) {
            String base=name;
            while(!pieces.containsKey(base)) {
                int dot=base.lastIndexOf('.');
                if(dot<0)return null;
                base=base.substring(0,dot);
            }
            return base;
        }

        boolean restricted(String base,String name,boolean external) {
            return readOnly.contains(base) || external && exportedReadOnly.getOrDefault(name,exportedReadOnly.getOrDefault(base,false));
        }

        Piece resolvePiece(String name,Node where,boolean writing,boolean external) {
            String base=containingPiece(name);
            if(base==null)return null;
            if(external&&!published.contains(base)&&!published.contains(name))throw error(where,"UNKNOWN_OR_PRIVATE",name);
            if(writing && restricted(base,name,external))
                throw error(where,"READONLY",name);
            Piece outer=pieces.get(base);
            if(name.equals(base))return outer;
            Piece inner=outer.frame.resolvePiece(name.substring(base.length()+1),where,writing,true);
            if(inner==null)return null;
            var poses=new LinkedHashMap<String,PartPose>();
            inner.mapping.forEach((key,value)->poses.put(key,new PartPose(outer.destination(value.destination),
                    outer.pose(value.destination).compose(value.transform),value.mode,value.anchor,value.site)));
            return new Piece(inner.frame,outer.pose(inner.part).compose(inner.transform),
                    outer.destination(inner.part),inner.placement,poses);
        }

        void checkOpen(Decl body,Node where) {
            if(!Set.of("structure","redstone","impl").contains(body.kind()))
                throw error(where,"PRIVATE","不能读写封装体内部 "+definitions.name(body));
        }

        Selection select(Expr e) { return select(e,true); }
        Selection select(Expr e,boolean writing) {
            var index=asIndex(e);
            if(index!=null && isCellIndex(index))return selectIndex(index,writing,vars);
            var v=value(e);
            if(v instanceof Region r)return selectRegion(r,e,writing);
            var p=pos(v);
            return new Selection(Region.box(p,p),path);
        }

        Selection selectRegion(Region region,Node where,boolean writing) {
            String owner=null;
            Region area=region;
            var accesses=regionHandles.getOrDefault(region,Set.of());
            // Two views into the same owner may be combined, but never grant any intervening cells.
            var allowed=new HashMap<String,Region>();
            for(var a:accesses)if(a.limit!=null)allowed.merge(a.owner,a.limit,Region::union);
            for(var access:accesses) {
                if(writing && access.readonly)throw error(where,"READONLY","区域来自只读实例");
                String target=access.owner;
                if(access.handle==null && target.equals(path))continue;
                if(access.handle!=null) {
                    var placement=locations.get(access.handle.instance);
                    if(placement==null)throw error(where,"UNPLACED",access.handle+" 尚未放置");
                    target=placement.path;
                }
                String relative=relative(access.via==null?target:access.via,where);
                var piece=resolvePiece(relative,where,writing,false);
                if(piece==null)throw error(where,"UNKNOWN_OR_PRIVATE",target);
                if(access.limit!=null && !area.subtract(allowed.get(access.owner)).isEmpty())
                    throw error(where,"PRIVATE",target+" 超出了公开区域");
                if(access.handle!=null)area=region.transform(piece.transform);
                if(writing && owner!=null && !owner.equals(target))
                    throw error(where,"OWNERSHIP","不能跨实例写入合并区域 "+owner+"、"+target);
                owner=target;
                if(writing && piece.frame.size!=null) {
                    var bounds=Region.fixed(piece.frame.size,piece.frame.origin).transform(piece.transform);
                    if(!area.subtract(bounds).isEmpty())throw error(where,"BOUNDS",target+" "+area.min());
                }
            }
            return new Selection(area,owner==null?path:owner);
        }

        Selection selectIndex(Index i,boolean writing,Map<String,Object> scope) {
            String base=ref(i.target(),scope,writing);
            Region area=indices(i.indices(),scope);
            if(regionHandles.containsKey(area)) {
                var from=selectRegion(area,i,writing);
                if(base.equals("self"))return from;
            }
            if(base.equals("self")) {
                if(size!=null && !area.subtract(Region.fixed(size,origin)).isEmpty())throw error(i,"BOUNDS",path+" "+area.min());
                return new Selection(area,path);
            }
            Piece p=resolvePiece(base,i,writing,false);
            if(p==null)throw error(i,"UNKNOWN_OR_PRIVATE",base);
            checkOpen(p.frame.decl,i);
            if(!part.equals(p.part))throw error(i,"CROSS_PART",base+" 不属于当前分区 "+part);
            if(p.frame.size!=null&&!area.subtract(Region.fixed(p.frame.size,p.frame.origin)).isEmpty())
                throw error(i,"BOUNDS",base+" "+area.min());
            return new Selection(area.transform(p.transform),p.frame.path);
        }

        Source trace(Expr e,String reason) { return trace(e,path,reason); }

        JsonObject recordOrigin(Source effective,Source use,Collection<Source> upstream) {
            aggregateOrigins.forward(effective,upstream);
            var row=Json.obj("path",path,"part",part,"source",effective,"use",use,"inputs",upstream,"indices",activeIndices);
            if(currentOperation!=null)row.add("ordinal",currentOperation.get("ordinal"));
            records("originChains").add(row);
            return row;
        }

        private Source contextual(Source origin) {
            if(activeIndices.isEmpty())return origin;
            var chain=new ArrayList<>(origin.chain());
            for(var index:activeIndices) {
                String name=index.get("name").getAsString();
                JsonElement value=index.get("value");
                if(value.isJsonObject() && value.getAsJsonObject().has("value"))
                    value=value.getAsJsonObject().get("value");
                String label=value.isJsonPrimitive()?value.getAsString():"#"+index.get("ordinal").getAsInt();
                chain.add(index.get("path").getAsString()+"["+name+"="+label+"] #"+index.get("ordinal").getAsInt());
            }
            return new Source(origin.file(),origin.line(),origin.column(),origin.start(),origin.end(),origin.path(),origin.reason(),chain);
        }

        private Source direct(Node e,String target,String reason) {
            var use=source(e,target,reason);
            var effective=contextual(use);
            recordOrigin(effective,use,List.of());
            return effective;
        }

        Source trace(Expr e,String target,String reason) {
            if(literalCells)return contextual(source(e,target,reason));
            var upstream=reads.sources(e);
            var controls=reads.controls(e);
            var expression=reads.valueExpression(e);
            if(upstream.isEmpty() && controls.isEmpty() && expression==e && reads.returns(e).isEmpty()) {
                var effective=direct(e,target,reason);
                reads.retain(effective,e);
                return effective;
            }
            var first=upstream.size()==1?upstream.iterator().next():source(expression,target,reason);
            var chain=new ArrayList<String>();
            for(var prev:upstream) {
                chain.addAll(prev.chain());
                chain.add(prev.path()+" @ "+prev.file()+":"+prev.line()+":"+prev.column());
            }
            chain.add(target+" @ "+e.span().location());
            var effective=contextual(new Source(first.file(),first.line(),first.column(),first.start(),first.end(),first.path(),reason,chain));
            var inputs=new LinkedHashSet<>(upstream);
            inputs.addAll(controls);
            var row=recordOrigin(effective,source(e,target,reason),inputs);
            reads.retain(effective,e);
            if(!controls.isEmpty())row.add("controls",Json.GSON.toJsonTree(controls));
            if(!reads.returns(e).isEmpty())row.add("returns",Json.GSON.toJsonTree(reads.returns(e)));
            if(expression!=e)row.add("selected",Json.GSON.toJsonTree(source(expression,target,reason)));
            return effective;
        }

        void assign(Assign a) {
            if(a.target() instanceof Name n && !vars.containsKey(n.name())) {
                if(Set.of("size","origin").contains(n.name()))assembly.ordinary(part,a);
                switch(n.name()) {
                    case "size" -> {
                        if(a.value() instanceof Name auto && auto.name().equals("auto"))size=null;
                        else {
                            size=pos(value(a.value()));
                            Region.fixed(size,origin);
                            obligation(a,"size","STATIC").add("value",Json.GSON.toJsonTree(size));
                        }
                    }
                    case "origin" -> {origin=pos(value(a.value()));explicitOrigin=true;}
                    case "up" -> up=String.valueOf(value(a.value()));
                    case "policy","writePolicy" -> writePolicy=policyName(a.value());
                    case "forward" -> forward=String.valueOf(value(a.value()));
                    case "contract","startup" -> {
                        var record=new TransportContracts(this).read(a.value());
                        boolean startup=n.name().equals("startup");
                        var checks=TransportContracts.kind(record,"contracts")?
                                record.getAsJsonArray("records").asList():List.<JsonElement>of(record);
                        for(var row:checks) {
                            var protocol=row.getAsJsonObject();
                            var kind=startup?"startup":"transfer";
                            if(!TransportContracts.kind(protocol,kind))throw error(a,"CONTRACT","需要 "+kind);
                            var check=obligation(a,kind,"WORLD");
                            check.add("protocol",protocol);
                            check.addProperty("id",id("requirement",check.toString()));
                        }
                    }
                    default -> throw error(a,"UNKNOWN_OR_PRIVATE",n.name());
                }
                return;
            }
            var index=asIndex(a.target());
            if(index!=null && isCellIndex(index) || a.target() instanceof Member m && exportedArea(m)) {
                write(select(a.target()),a.value(),a,false);
                return;
            }
            eval.assign(a,vars,variableTypes);
            String name=reads.root(a);
            var updated=indexed(vars.get(name),name,"");
            vars.put(name,updated);
            groups.observe(updated,a);
            if(a.target() instanceof Name)argSources.put(name,trace(a.value(),child(path,name),"assignment"));
            else {
                var assigned=trace(a.value(),child(path,definitions.text(a.target())),"assignment");
                var root=direct(a,child(path,name),"assignment");
                reads.write(a,argSources.get(name),assigned,root);
                argSources.put(name,root);
            }
        }

        void bind(Binding b,boolean readonly) {
            declare(b.name(),b);
            if(TransportContracts.record(b.value())) {
                vars.put(b.name(),new TransportContracts(this).read(b.value()));
                argSources.put(b.name(),direct(b,child(path,b.name()),"contract"));
                return;
            }
            if(b.kind().equals("entity")) {entity(b);return;}
            if(b.kind().equals("bind")) {
                var type=PortContracts.portType(eval.resolveType(b.type(),vars),vars);
                if(!type.electrical() || type.bundle())throw error(b,"BIND_TYPE","单个探针需要单通道电信号");
                Pos p;
                var i=asIndex(b.value());
                if(i!=null && wires.containsKey(rawRef(i.target(),vars))) {
                    String wire=rawRef(i.target(),vars);
                    if(i.indices().size()!=1) throw error(i,"WIRE_INDEX",wire+" 需要单个线路下标");
                    int bit=integer(value(i.indices().getFirst()));
                    var points=wires.get(wire);
                    if(bit<0 || bit>=points.size())throw error(i,"WIRE_INDEX",wire+"["+bit+"] 长度 "+points.size());
                    p=points.get(bit);
                } else if(i!=null && isCellIndex(i)) {
                    var bound=select(i,false).cells();
                    if(bound.size()!=1)throw error(i,"BIND_TYPE","需要单格探针");
                    p=bound.min();
                } else throw error(b,"WIRE","未知线路 "+ref(b.value()));
                var cell=cells.get(new Address(part,p));
                if(cell==null || !cell.material())throw error(b,"BIND_MISSING",p.key()+" 无实物");
                verifyContact(new Address(part,p),b);
                var source=source(b,child(path,b.name()),"bind");
                probes.putIfAbsent(new Address(part,p),source);
                networks.add(Json.obj("name",b.name(),"position",p,"type",type.name(),"path",path,"part",part,
                        "owner",cell.owner(),"source",source));
                var binding=obligation(b,"bind","STATIC");
                binding.addProperty("name",child(path,b.name()));
                binding.addProperty("type",type.name());
                binding.addProperty("owner",cell.owner());
                binding.add("pos",Json.GSON.toJsonTree(p));
                binding.add("holder",Json.GSON.toJsonTree(cell.origin()));
                vars.put(b.name(),p);return;
            }
            Object result=eval.binding(b,vars);
            ResourceValues.check(profile,b.type(),result,b);
            if(readonly) {
                if(result instanceof Handle h)result=h.asReadonly();
                else if(result instanceof Decl d)result=new Eval.ReadOnly(d);
                else result=eval.check(result,"readonly "+Eval.typeOf(result),vars);
            }
            if(b.kind().equals("var") && !readonly)
                variableTypes.put(b.name(),b.type()==null?Eval.typeOf(result):eval.resolveType(b.type(),vars));
            var origin=trace(b.value(),child(path,b.name()),"binding");
            argSources.put(b.name(),origin);
            vars.put(b.name(),indexed(result,b.name(),""));
        }

        private Pos contactOrigin(Frame frame) {
            if(site==null || site.anchorName()==null)return frame.anchor;
            var point=frame.named.get(site.anchorName());
            if(point==null)throw error(frame.decl,"IMPL_CONTACT","缺少选定锚点 "+site.anchorName());
            return point;
        }

        void checkInterface(Frame body) {
            ImplSelector.parameters(decl,vars,eval,body.decl,body.vars,body.eval);
            // Ports re-exported by the contract were checked as members by the source checker.
            // Keep them in the public view alongside its directly declared physical contacts.
            var exposed=new LinkedHashMap<String,Blueprint.Port>();
            for(var stmt:decl.body())if(stmt instanceof Expose e) {
                for(String name:new ArrayList<>(body.ports.keySet()))
                    if(name.equals(e.alias()) || name.startsWith(e.alias()+"["))
                        exposed.put(name,body.ports.remove(name));
            }
            ImplSelector.ports(decl,vars,body.ports,this::value,eval);
            body.ports.putAll(exposed);
            for(var statement:decl.body()) {
                var p=portOf(statement);
                if(p==null || p.at()==null)continue;
                var type=PortContracts.portType(eval.resolveType(p.type(),vars),vars);
                var points=portPoints(p,type,select(p.at(),false));
                for(int bit=0;bit<points.size();bit++) {
                    var name=type.label(p.name(),bit);
                    var actual=body.ports.get(name);
                    var expected=points.get(bit).sub(contactOrigin(this));
                    var position=actual.pos().sub(contactOrigin(body));
                    if(!part.equals(actual.part()) || !expected.equals(position))
                        throw error(p,"IMPL_CONTACT",name+" 相对锚点接触格不符，要求 "+part+"/"+expected.key()+
                                "，实际 "+actual.part()+"/"+position.key());
                }
            }
        }

        /** A Component<T> argument supplies a replaceable implementation of T at the same instance path. */
        private void runProvider(Construction instance,Map<String,Source> passed) {
            var priorOwner=implementationOwner;
            var priorPath=implementationPath;
            int index=instances.size();
            var obligations=records("obligations");
            int begin=obligations.size();
            implementationOwner=definitions.name(decl);
            implementationPath=path;
            try {
                run(instance.arguments,passed);
                registerPorts();
            } finally {
                implementationOwner=priorOwner;
                implementationPath=priorPath;
            }
            var contract=instance.contract;
            var expected=new Frame(contract.declaration,path,part);
            expected.site=site;
            expected.vars.putAll(contract.arguments);
            expected.argSources.putAll(passed);
            expected.locals.addAll(expected.vars.keySet());
            var header=Json.obj("definition",definitions.name(expected.decl),"definitionSpan",expected.decl.span(),
                    "parameters",argumentValue(contract.arguments),"origins",passed,
                    "parameterDeclarations",EntryBinding.declarations(expected.decl));
            instances.get(index).add("contract",header);
            int boundary=obligations.size();
            expected.contractStatements();
            expected.registerTiming(expected.decl.body());
            if(expected.decl.body().stream().anyMatch(s->s instanceof Block b && b.kind().equals("logic")))
                records("providerBindings").add(Json.obj("path",path,"definition",definitions.canonicalName(expected.decl),
                        "bindings",new IrValues(Expansion.this).freeze(expected.vars,true)));
            try {
                expected.checkInterface(this);
                var original=new JsonArray();
                var supplied=new JsonArray();
                for(int i=begin;i<obligations.size();i++)(i<boundary?supplied:original).add(obligations.get(i));
                ContractRefinement.check(path,original,supplied);
                ImplSelector.timing(expected.decl,expected.vars,decl,vars);
            } catch(IllegalArgumentException ex) {
                throw error(instance.call,"INTERFACE",definitions.name(decl)+" 不满足 "+definitions.name(expected.decl)+"，"+ex.getMessage());
            }
            for(var statement:expected.decl.body()) {
                var declared=expected.portOf(statement);
                String name=declared!=null?declared.name():statement instanceof Expose e?e.alias():null;
                if(name==null)continue;
                for(var p:ports.values())if(p.name().equals(name) || p.name().startsWith(name+"[")) {
                    expected.addPort(p,declared==null?statement:declared);
                    var detail=portDetails.computeIfAbsent(p.name(),k->new JsonObject());
                    detail.add("contractIndex",expected.portDetails.get(p.name()).get("index"));
                }
            }
        }

        List<Pos> portPoints(Port p,PortContracts.Type type,Selection at) {
            if(at.cells().size()!=type.width())
                throw error(p,"PORT_WIDTH",p.name()+" 需要 "+type.width()+" 格，实际 "+at.cells().size());
            List<Pos> points=new ArrayList<>();
            // Region canonicalizes its coordinates. Recover the declared lane order before any mirror.
            if(type.bundle() && p.at() instanceof Index index && index.indices().size()==3) {
                Piece piece=resolvePiece(ref(index.target()),p,false,false);
                var axes=new ArrayList<List<Integer>>();
                for(var expr:index.indices()) {
                    Object n=value(expr);
                    axes.add(n instanceof Eval.Range r?r.values():List.of(integer(n)));
                }
                for(int z:axes.get(2)) for(int y:axes.get(1)) for(int x:axes.get(0)) {
                    var cell=new Pos(x,y,z);
                    points.add(piece==null?cell:piece.transform.at(cell));
                }
            } else at.cells().forEach(points::add);
            return points;
        }

        void physicalPorts(Port p,boolean readonly) {
            if(p.at()==null || p.face()==null) throw error(p,"UNBOUND",p.name());
            var at=select(p.at(),false);
            var type=PortContracts.portType(eval.resolveType(p.type(),vars),vars);
            String face=String.valueOf(value(p.face()));
            readonly|=readonlyPath(p.at(),vars) || readOnlyOwner(at.owner());
            var points=portPoints(p,type,at);
            for(int i=0;i<points.size();i++) {
                String name=type.label(p.name(),i);
                addPort(new Blueprint.Port(name,p.direction(),type.lane(),part,points.get(i),face,at.owner(),
                        type.bundle()?type.name():null,type.bundle()?i:null,readonly),p);
                contactSites.put(name,p);
            }
        }

        List<String> lanes(Expr expr) {
            String key=ref(expr);
            if(internal.containsKey(key))return List.of(key);
            var lanes=new ArrayList<String>();
            if(expr instanceof Index i && i.indices().size()==1 && value(i.indices().getFirst()) instanceof Eval.Range r) {
                for(int bit:r.values()) {
                    String lane=ref(i.target())+"["+bit+"]";
                    if(!internal.containsKey(lane))throw error(expr,"PORT_INDEX",lane);
                    lanes.add(lane);
                }
            } else {
                for(int i=0;internal.containsKey(key+"["+i+"]");i++)lanes.add(key+"["+i+"]");
            }
            if(lanes.isEmpty())throw error(expr,"UNKNOWN_OR_PRIVATE",key);
            return lanes;
        }

        String connectorName(Connect c) {
            if(c.using()==null)return "auto";
            if(c.using() instanceof Name bound && bound.name().equals("Threshold(1)"))return bound.name();
            if(c.using() instanceof Call call && key(call.callee()).equalsIgnoreCase("Threshold")) {
                int minimum=call.args().isEmpty()?1:integer(value(call.args().getFirst().value()));
                if(minimum!=1)throw error(call,"CONNECTOR_MISSING","Threshold("+minimum+") 需要对应参考强度的比较器");
                return "Threshold(1)";
            }
            return definitions.text(c.using());
        }

        /** Place a locked, source-defined connector and route to both of its real interfaces. */
        private void registeredConnection(Connect c,ConnectorCatalog.Binding binding,List<String> from,List<String> to) {
            var left=internal.get(from.getFirst());
            var right=internal.get(to.getFirst());
            if(!left.part().equals(right.part()))
                throw error(c,"CROSS_PART","普通连接体不能越过分区 "+binding.alias());
            String alias="$connector"+pieces.keySet().stream().filter(name->name.startsWith("$connector")).count();
            String handleName=alias+"$source";
            Expr using=c.using();
            var args=using instanceof Call call ? call.args():List.<Arg>of();
            var call=new Call(new Name(binding.entry().name(),using.span()),args,using.span());
            var handle=construct(binding.entry(),call,vars,false);
            var place=new Place(new Name(handleName,using.span()),alias,null,"auto",Map.of(),c.span());
            var parent=currentOperation;
            vars.put(handleName,handle);
            try {
                currentOperation=operation(place);
                currentOperation.addProperty("connector",binding.alias());
                currentOperation.addProperty("version",binding.version());
                place(place,"private");
            } finally { vars.remove(handleName);currentOperation=parent; }
            String owner=locations.get(handle.instance).path;
            String local=relative(owner,c);
            var body=pieces.get(local).frame;
            var input=new Name(child(local,binding.input()),using.span());
            var output=new Name(child(local,binding.output()),using.span());
            var sources=lanes(input);
            var destinations=lanes(output);
            if(sources.size()!=from.size() || destinations.size()!=to.size())
                throw error(c,"PORT_WIDTH","连接体入口和出口位宽不符 "+binding.alias());
            for(var pin:body.ports.values())if(!pin.direction().equals("output") &&
                    !sources.contains(child(local,pin.name())))
                throw error(c,"CONNECTOR_INPUT","连接体仍有未闭合输入 "+child(owner,pin.name()));
            var protocol=Json.obj("connectorId",binding.alias(),"entry",definitions.name(binding.entry()),
                    "package",binding.owner(),"version",binding.version(),"instance",owner,
                    "input",child(owner,binding.input()),"output",child(owner,binding.output()),
                    "sources",from.stream().map(s->child(path,s)).toList(),
                    "destinations",to.stream().map(s->child(path,s)).toList());
            var declared=new JsonArray();
            for(var row:records("obligations")) {
                var check=row.getAsJsonObject();
                if(!"transfer".equals(check.get("operation").getAsString()) || !owner.equals(check.get("path").getAsString()))continue;
                var rule=check.getAsJsonObject("protocol");
                if(rule.get("sources").equals(Json.GSON.toJsonTree(sources.stream().map(s->child(path,s)).toList())) &&
                        rule.get("destinations").equals(Json.GSON.toJsonTree(destinations.stream().map(s->child(path,s)).toList())))
                    declared.add(rule);
            }
            if(!body.logic && declared.isEmpty())
                throw error(c,"CONNECTOR_RELATION",binding.alias()+" 未声明这对端口的传输关系");
            protocol.add("contracts",declared);
            protocol.addProperty("behavior",body.logic?"logic":"transfer");
            records("connectorInstances").add(protocol);
            var check=obligation(c,"connector","STATIC");
            check.addProperty("connector",binding.alias());
            check.add("protocol",protocol);
            connection(new Connect(c.from(),input,null,c.span()));
            connection(new Connect(output,c.to(),null,c.span()));
        }

        void connection(Connect c) {
            var from=lanes(c.from());
            var to=lanes(c.to());
            if(readonlyPath(c.to(),vars))throw error(c.to(),"READONLY","只读视图不能接收写入");
            var registration=definitions.connector(decl,c.using());
            if(registration!=null) {
                registeredConnection(c,registration,from,to);
                return;
            }
            if(from.size()!=to.size())throw error(c,"PORT_WIDTH",from+" -> "+to);
            String via=connectorName(c);
            for(int i=0;i<from.size();i++) {
                String a=from.get(i),b=to.get(i);
                var va=internal.get(a);
                var vb=internal.get(b);
                boolean explicit=c.from() instanceof Index || c.to() instanceof Index;
                var check=obligation(c,"connection","LAYOUT");
                check.addProperty("sourcePath",child(path,a));
                check.addProperty("destinationPath",child(path,b));
                check.addProperty("connector",via);
                check.addProperty("explicitMapping",explicit);
                check.add("sourceLane",Json.GSON.toJsonTree(va.lane()));
                check.add("destinationLane",Json.GSON.toJsonTree(vb.lane()));
                JsonObject protocol;
                try {
                    protocol=va.part().equals(vb.part())?PortContracts.contract(va,vb,via):
                            PortContracts.crossPartition(va,vb,via);
                    TransportContracts.link(this,a,b,records("obligations"),protocol);
                } catch(IllegalArgumentException failure) { throw new SyntaxError(c.span(),failure.getMessage()); }
                check.add("protocol",protocol);
                edges.add(Json.obj("from",a,"to",b,"network",networks.size(),"explicitMapping",explicit,"source",c.span(),
                        "using",via,"protocol",protocol));
                networks.add(Json.obj("instance",path,"from",a,"to",b,"fromType",va.aggregate(),"fromLane",va.lane(),
                        "toType",vb.aggregate(),"toLane",vb.lane(),"explicitMapping",explicit,"source",c.span(),
                        "part",va.part(),"toPart",vb.part(),"using",via,"indices",activeIndices,"protocol",protocol));
                if(!va.part().equals(vb.part())) {
                    if(via.equals("auto")) throw error(c,"CROSS_PART","需要跨维度连接器");
                    links.add(Json.obj("from",a,"to",b,"using",via,"source",c.span(),
                            "instance",path,"part",va.part(),"toPart",vb.part(),"protocol",protocol));
                } else {
                    layout=true;
                    Expr selected=c.using() instanceof Call && via.equals("Threshold(1)")?new Name(via,c.using().span()):c.using();
                    connect.add(new Connect(new Name(a,c.from().span()),new Name(b,c.to().span()),selected,c.span()));
                }
            }
        }

        void addPort(Blueprint.Port p, Node where) {
            if(p.pos()!=null)PortContracts.validate(p);
            if (ports.putIfAbsent(p.name(),p)!=null) throw error(where,"DUPLICATE_PORT",p.name());
            if(portDetails.containsKey(p.name()))return;
            var check=obligation(where,"port","STATIC");
            check.addProperty("name",child(path,p.name()));
            check.addProperty("port",p.name());
            check.addProperty("contactFixed",where instanceof Port port && port.at()!=null);
            check.addProperty("status","UNKNOWN");
            if(where instanceof Expose e) {
                var exposure=expose.get(p.name());
                if(exposure!=null) {
                    check.addProperty("target",child(path,exposure.source));
                    var input=internal.get(exposure.source);
                    if(input!=null && input.lane()!=null)check.addProperty("sourceLane",input.lane());
                }
            }
            describePort(check,p);
            portDetails.put(p.name(),Json.obj("index",records("obligations").size()-1));
        }

        private void describePort(JsonObject check,Blueprint.Port p) {
            check.addProperty("owner",p.owner());
            check.addProperty("direction",p.direction());
            check.addProperty("type",p.type());
            check.addProperty("part",p.part());
            check.addProperty("readonly",p.readonly());
            if(p.aggregate()!=null)check.addProperty("aggregate",p.aggregate());
            if(p.lane()!=null)check.addProperty("lane",p.lane());
            if(p.pos()!=null)check.add("pos",Json.GSON.toJsonTree(p.pos()));
            if(p.face()!=null)check.addProperty("face",p.face());
        }

        void registerPorts() {
            var checks=records("obligations");
            for(var p:ports.values()) {
                var detail=portDetails.get(p.name());
                if(detail==null)continue;
                for(var key:List.of("index","contractIndex"))if(detail.has(key)) {
                    var check=checks.get(detail.get(key).getAsInt()).getAsJsonObject();
                    describePort(check,p);
                    if(p.pos()!=null && check.has("contactFixed") && check.get("contactFixed").getAsBoolean()) {
                        var origin=site!=null && site.anchorName()!=null?named.getOrDefault(site.anchorName(),anchor):anchor;
                        check.add("relativePos",Json.GSON.toJsonTree(p.pos().sub(origin)));
                    }
                    if(p.pos()!=null && p.face()!=null)check.addProperty("status","PASS");
                }
            }
        }
        boolean readOnlyOwner(String owner) {
            if(owner.equals(path) || !path.isEmpty() && !owner.startsWith(path+"."))return false;
            return readOnlyPiece(path.isEmpty()?owner:owner.substring(path.length()+1),false);
        }

        // Re-exporting an old alias must also respect each intervening owner's public view.
        boolean readOnlyPiece(String name,boolean external) {
            String base=containingPiece(name);
            if(base==null)return false;
            return restricted(base,name,external) || !name.equals(base)
                    && pieces.get(base).frame.readOnlyPiece(name.substring(base.length()+1),true);
        }

        void expose(Expose e) {
            if(stored(e.target(),vars) instanceof Handle h) {
                if(h.declaration().kind().equals("machine"))
                    throw error(e,"MACHINE_REUSE","整机须分别转出端口或分区");
                String member=ref(e.target());
                Handle view=readOnlyOwner(child(path,member))?h.asReadonly():h;
                declare(e.alias(),e);
                vars.put(e.alias(),view);
                exportHandle(e.alias(),member,view);
                return;
            }
            var index=asIndex(e.target());
            if(index!=null && isCellIndex(index) || stored(e.target(),vars) instanceof Region
                    || e.target() instanceof Member m && exportedArea(m)) {
                var selected=select(e.target(),false);
                boolean readonly=readonlyPath(e.target(),vars) || readOnlyOwner(selected.owner())
                        || regionHandles.getOrDefault(selected.cells(),Set.of()).stream().anyMatch(Access::readonly);
                var view=new AreaView(selected.cells(),selected.owner(),readonly,e,part,ownerPose(selected.owner()));
                declare(e.alias(),e);
                vars.put(e.alias(),readonly?readonlyRegion(view.area):view.area);
                exportedAreas.put(e.alias(),view);
                return;
            }
            if(stored(e.target(),vars) instanceof Pos pos) {
                if(named.putIfAbsent(e.alias(),pos)!=null)throw error(e,"DUPLICATE",e.alias());
                return;
            }
            var names=lanes(e.target());
            boolean vector=names.size()>1 || !names.getFirst().equals(ref(e.target()));
            boolean readonly=readonlyPath(e.target(),vars);
            for(int i=0;i<names.size();i++) {
                String name=names.get(i);
                var port=internal.get(name);
                String alias=vector?e.alias()+"["+i+"]":e.alias();
                String aggregate=port.aggregate();
                if(!vector)aggregate=null;
                else if(aggregate!=null)aggregate=aggregate.replaceFirst("<[0-9]+>","<"+names.size()+">");
                var view=new Exposure(e,name,aggregate,aggregate==null?null:i,readonly||port.readonly());
                if(expose.putIfAbsent(alias,view)!=null)throw error(e,"DUPLICATE_PORT",alias);
                networks.add(Json.obj("instance",path,"publicName",alias,"sourceName",name,"sourceType",port.aggregate(),
                        "sourceLane",port.lane(),"source",e.span()));
            }
        }

        private boolean exportedArea(Member m) {
            if(!(stored(m.target(),vars) instanceof Handle h) || !locations.containsKey(h.instance))return false;
            var host=resolvePiece(relative(locations.get(h.instance).path,m),m,false,false);
            return host!=null && host.frame.exportedAreas.containsKey(m.name());
        }

        Transform ownerPose(String target) {
            return ownerBinding(target).transform;
        }

        PartPose ownerBinding(String target) {
            var here=new PartPose(part,Transform.IDENTITY,"local",anchor,decl.span());
            if(path.equals(target))return here;
            String local=path.isEmpty()?target:target.substring(path.length()+1);
            String base=containingPiece(local);
            if(base==null)return here;
            var piece=pieces.get(base);
            var owner=piece.frame.ownerBinding(target);
            String from=owner.destination;
            if(piece.mapping.size()==1 && !piece.mapping.containsKey(from))from=piece.mapping.keySet().iterator().next();
            return new PartPose(piece.destination(from),piece.pose(from).compose(owner.transform),piece.placement.mode(),
                    owner.anchor,piece.placement.span());
        }

        Region resolvedArea(AreaView view) {
            return view.area.transform(ownerPose(view.owner).compose(view.ownerPose.inverse()));
        }

        private void exportHandle(String alias,String member,Handle view) {
            published.add(member);
            exportedInstances.put(alias,view);
            exportedReadOnly.merge(member,view.readonly,Boolean::logicalAnd);
        }

        void publish(String alias,Exposure e,Blueprint.Port p) {
            if(p==null)throw error(e.declaration,"UNKNOWN_OR_PRIVATE",e.source);
            addPort(new Blueprint.Port(alias,p.direction(),p.type(),p.part(),p.pos(),p.face(),p.owner(),
                    e.aggregate,e.lane,e.readonly),e.declaration);
        }

        boolean jointlyOwned(Address at,String owner) {
            return assembly.coOwners.getOrDefault(at,Set.of()).contains(owner);
        }

        boolean canReference(Address at,String owner) {
            var cell=cells.get(at);
            return cell==null || cell.owner().equals(owner) || jointlyOwned(at,owner);
        }

        void verifySharing() {
            assembly.resolve(this,Expansion.this);
        }

        void verifyContacts() {
            for(var view:exportedAreas.values())for(var point:resolvedArea(view)) {
                budget.spend(WorkBudget.Kind.REGION,"expose "+view.part+"/"+point.key());
                var cell=cells.get(new Address(view.part,point));
                if(cell!=null && !canReference(new Address(view.part,point),view.owner))
                    throw error(view.declaration,"PRIVATE",point.key()+" 属于 "+cell.owner()+"，不能通过父坐标公开");
            }
            contactSites.forEach((name,site)->{
                var port=ports.get(name);
                verifyPortContact(port,site);
            });
        }

        void verifyPortContact(Blueprint.Port port,Node where) {
            verifyContact(new Address(port.part(),port.pos()),where,port);
        }

        void verifyContact(Address address,Node where) {
            verifyContact(address,where,null);
        }

        private void verifyContact(Address address,Node where,Blueprint.Port requested) {
            Cell cell=cells.get(address);
            if(cell==null)return;
            String direct=inheritedCells.get(address);
            for(var entry:pieces.entrySet()) {
                var piece=entry.getValue();
                String owner=piece.frame.path;
                if(!entry.getKey().equals(direct) && !cell.owner().equals(owner) && !cell.owner().startsWith(owner+"."))continue;
                if(Set.of("component","machine").contains(piece.frame.decl.kind())) {
                    for(var publicPort:piece.frame.ports.keySet()) {
                        var pin=internal.get(child(entry.getKey(),publicPort));
                        if(pin==null || !pin.part().equals(address.part) || !address.pos.equals(pin.pos()))continue;
                        if(requested==null && where instanceof Binding probe) {
                            if(pin.type().equals(eval.resolveType(probe.type(),vars)))return;
                            continue;
                        }
                        if(requested==null || !requested.direction().equals(pin.direction())
                                || !requested.type().equals(pin.type()) || !Pos.dir(requested.face()).equals(Pos.dir(pin.face()))
                                || !Objects.equals(requested.aggregate(),pin.aggregate())
                                || !Objects.equals(requested.lane(),pin.lane()))continue;
                        if(pin.readonly() && !requested.readonly())
                            throw error(where,"READONLY","不能通过外层坐标将只读端口改为可写 "+pin.name());
                        return;
                    }
                    throw error(where,"PRIVATE",address.pos.key()+" 属于封装实例 "+owner+"，请通过公开端口连接或转出");
                }
                var parts=piece.mapping.isEmpty()?Set.of(piece.frame.part):piece.mapping.keySet();
                for(String sourcePart:parts) {
                    if(!piece.destination(sourcePart).equals(address.part))continue;
                    var inverse=piece.pose(sourcePart).inverse();
                    var local=new Address(sourcePart,inverse.at(address.pos));
                    if(!piece.frame.cells.containsKey(local))continue;
                    var port=requested==null?null:new Blueprint.Port(requested.name(),requested.direction(),requested.type(),
                            sourcePart,local.pos,inverse.direction(requested.face()),requested.owner(),requested.aggregate(),
                            requested.lane(),requested.readonly());
                    piece.frame.verifyContact(local,where,port);
                }
                return;
            }
        }

        // Capture edits to a not-yet-placed structure in its local coordinates. Its eventual
        // placement supplies the actual owner; the edit keeps the original lexical values and source.
        boolean initialize(Stmt stmt) {
            Expr target=switch(stmt) {
                case Assign a -> a.target();
                case Block b when Set.of("patch","inventory").contains(b.kind()) -> b.subject();
                case Command c when Set.of("fill","override","clear","reserve","replace").contains(c.kind()) ->
                        c.args().get(c.kind().equals("replace")?2:0);
                default -> null;
            };
            if(target==null)return false;
            var index=asIndex(target);
            Handle handle;
            Region area;
            if(index!=null && stored(index.target(),vars) instanceof Handle h && !locations.containsKey(h.instance)) {
                handle=h;
                area=indices(index.indices(),vars);
            } else if(!(stmt instanceof Assign) && stored(target,vars) instanceof Region r && regionHandles.containsKey(r)) {
                var accesses=regionHandles.get(r);
                var candidate=accesses.stream().map(Access::handle).filter(Objects::nonNull)
                        .filter(h->!locations.containsKey(h.instance)).findFirst();
                if(candidate.isEmpty())return false;
                if(accesses.size()!=1)throw error(stmt,"OWNERSHIP","未放置实例的初始化不能合并多个区域所有者");
                if(accesses.iterator().next().readonly)throw error(target,"READONLY","只读区域不能用于初始化");
                handle=candidate.get();
                area=r.transform(Transform.IDENTITY);
            } else return false;
            if(handle.readonly)throw error(target,"READONLY",handle.toString());
            checkOpen(handle.declaration(),target);
            var values=new LinkedHashMap<>(vars);
            values.put("$init",area);
            var self=new Index(new Name("self",target.span()),List.of(new Name("$init",target.span())),target.span());
            Stmt edit=switch(stmt) {
                case Assign a -> new Assign(self,a.value(),a.span());
                case Block b -> new Block(b.kind(),self,b.body(),b.span());
                case Command c -> {
                    var args=new ArrayList<>(c.args());
                    args.set(c.kind().equals("replace")?2:0,self);
                    yield new Command(c.kind(),c.name(),args,c.span());
                }
                default -> throw error(stmt,"PHASE","不支持的实例初始化");
            };
            initializations.computeIfAbsent(handle.instance,k->new ArrayList<>())
                    .add(new Initialization(edit,values,Map.copyOf(argSources),writePolicy));
            return true;
        }

        void applyInitializations(Construction instance,Frame nested) {
            var edits=initializations.get(instance);
            if(edits==null)return;
            var saved=new LinkedHashMap<>(nested.vars);
            var origins=new LinkedHashMap<>(nested.argSources);
            Eval original=nested.eval;
            String policy=nested.writePolicy;
            try {
                for(var edit:edits) {
                    nested.vars.clear(); nested.vars.putAll(edit.values);
                    nested.argSources.clear(); nested.argSources.putAll(edit.origins);
                    nested.eval=nested.evaluator(edit.stmt.span().file());
                    nested.writePolicy=edit.policy;
                    nested.statements(List.of(edit.stmt));
                }
            } finally {
                nested.vars.clear(); nested.vars.putAll(saved);
                nested.argSources.clear(); nested.argSources.putAll(origins);
                nested.eval=original;
                nested.writePolicy=policy;
            }
        }

        void place(Place p,String access) {
            boolean mapping=p.mode().equals("parts");
            if(!mapping)assembly.ordinary(part,p);
            else if(assembly.insidePart)throw error(p,"PART_MAPPING","逐区映射属于分区外层");
            boolean crossbar=p.instance() instanceof Call builtin && builtin.callee() instanceof Name n
                    && n.name().equals("Crossbar") && !vars.containsKey(n.name()) && !definitions.visible(decl).containsKey(n.name());
            Handle handle=null;
            if(!crossbar) {
                Object value=value(p.instance());
                if(!(value instanceof Handle h))throw error(p,"INSTANCE","需要已构造的实例");
                handle=h;
            }
            boolean readonly=access.equals("readonly") || handle!=null && handle.readonly;
            String declared=p.alias()==null?rawRef(p.instance(),vars):p.alias();
            String alias=declared;
            Element element=handle==null?null:handle.element;
            if(!iterations.isEmpty()) {
                if(element!=null && element.frame.equals(path)) {
                    if(p.alias()!=null)alias+=element.indices;
                    else if(!(p.instance() instanceof Index))alias=element.name;
                } else if(p.alias()!=null || !declared.contains("["))alias+=String.join("",iterations);
            }
            if(assembly.insidePart)alias=part+"."+alias;
            var previous=handle==null?null:locations.get(handle.instance);
            if(previous!=null) {
                String here=child(path,alias);
                if(element!=null)here=element.describe(here);
                throw error(p,"ALREADY_PLACED",handle+" 已在 "+previous.placement.span().location()+
                        " 放置为 "+previous.description()+"，不能再次放置为 "+here);
            }
            if((p.alias()!=null || p.instance() instanceof Call) && locals.contains(declared))
                throw error(p,"DUPLICATE_INSTANCE",declared);
            if(pieces.containsKey(alias)) {
                String candidate=alias+"@"+p.span().line()+"_"+p.span().column();
                alias=candidate;
                for(int i=2;pieces.containsKey(alias);i++)alias=candidate+"_"+i;
            }
            String owner=child(path,alias);
            if(currentOperation!=null) {
                currentOperation.addProperty("target",owner);
                currentOperation.addProperty("access",access);
                currentOperation.addProperty("readonly",readonly);
            }
            if(!access.equals("private"))published.add(alias);
            if(readonly)readOnly.add(alias);
            Frame nested;
            if(crossbar) {
                Call call=(Call)p.instance();
                nested=new Frame(decl,owner,part);
                var pars=new LinkedHashMap<String,Object>();
                int i=0;
                for(Arg a:call.args())pars.put(a.name()==null?List.of("lanes","pitch","margin","delay").get(i++):a.name(),value(a.value()));
                nested.crossbar=new Crossbar(integer(pars.getOrDefault("lanes",16)),integer(pars.getOrDefault("pitch",3)),
                        integer(pars.getOrDefault("margin",10)),ticks(pars.getOrDefault("delay",duration(4))),source(p,owner,"std.Crossbar"));
                nested.unresolved=true;
                instances.add(Json.obj("path",owner,"definition","std.Crossbar","kind","builtin","part",part,
                        "parameters",nested.crossbar,"origins",Map.of(),"definitionSpan",p.span()));
                for(String axis:List.of("X","Z"))for(int lane=0;lane<nested.crossbar.lanes/2;lane++)
                    for(String suffix:List.of("in","out")) {
                        String label=axis+lane+suffix;
                        nested.addPort(new Blueprint.Port(label,suffix.equals("in")?"input":"output","Signal<Bool>",
                                part,null,null,owner),p);
                    }
            } else {
                var instance=handle.instance;
                Decl d=instance.definition;

                if(!Set.of("machine","component","redstone","structure").contains(d.kind()))
                    throw error(instance.call,"PHASE","不能放置 "+d.kind());
                locations.put(instance,new Location(owner,p,element));
                nested=new Frame(d,owner,mapping?Blueprint.MAIN:part);
                if(!mapping)nested.assembly.inheritedDimension=assembly.dimension(part);
                if(p.options().containsKey("using")) {
                    var requested=p.options().get("using");
                    nested.implementation=definitions.resolve(decl,key(requested),requested);
                    nested.implementationScope=decl;
                }
                if(d.kind().equals("component") && (p.options().containsKey("in") || p.options().containsKey("anchor"))) {
                    var options=p.options();
                    var target=p.mode().equals("fixed") && p.at()!=null && !options.containsKey("relative") &&
                            !options.containsKey("rotate")?pos(value(p.at())):null;
                    nested.site=new ImplSelector.Site(options.containsKey("in")?(Region)value(options.get("in")):null,target,
                            options.containsKey("up")?String.valueOf(value(options.get("up"))):null,
                            options.containsKey("forward")?String.valueOf(value(options.get("forward"))):null,
                            options.containsKey("mirror")?definitions.text(options.get("mirror")).replace("\"",""):null,
                            options.containsKey("anchor")?key(options.get("anchor")):null);
                }
                var passed=new LinkedHashMap<String,Source>();
                instance.origins.forEach((name,origin)->{
                    var call=instance.call.span();
                    // A literal acquires its instance path only when the handle is placed. A
                    // forwarded value retains its original parameter, even through nested calls.
                    boolean direct=origin.reason().equals("default") ||
                            origin.file().equals(call.file()) && call.start()<=origin.start() && origin.end()<=call.end();
                    var qualified=child(owner,name);
                    String locator=direct?qualified:origin.path();
                    var chain=new ArrayList<>(origin.chain());
                    if (direct && !chain.isEmpty() && chain.getFirst().equals(origin.path())) chain.set(0,locator);
                    if(element!=null && !element.qualified().equals(owner))chain.add(element.qualified());
                    chain.add(qualified+" @ "+call.location());
                    var forwarded=new Source(origin.file(),origin.line(),origin.column(),origin.start(),origin.end(),
                            locator,origin.reason(),chain);
                    passed.put(name,forwarded);
                    recordOrigin(forwarded,source(instance.call,qualified,"argument"),List.of(origin));
                });
                if(instance.contract==null)nested.run(instance.arguments,passed);
                else nested.runProvider(instance,passed);
                if(!mapping && nested.assembly.partitions.size()>1)
                    throw error(p,"PART_MAPPING","多分区实例不能使用整体定位。请用 parts 分别映射 "+nested.assembly.partitions.keySet());
                if(!mapping && d.kind().equals("machine") && !decl.kind().equals("component"))
                    throw error(p,"MACHINE_REUSE","复用整机 "+d.name()+" 须通过元件明确转出公开端口或逐一映射分区");
                applyInitializations(instance,nested);
                groups.placed(handle,nested.ports.values());
                if(p.alias()!=null || p.instance() instanceof Call) {
                    declare(declared,p);
                    vars.put(declared,readonly?handle.asReadonly():handle);
                    argSources.remove(declared);
                }
                if(outerScope==null && Set.of("structure","redstone").contains(decl.kind()))
                    exportHandle(declared,alias,readonly?handle.asReadonly():handle);
            }
            if (nested.occupied.isEmpty() && !nested.unresolved)throw error(p,"NO_PHYSICAL_SIZE",owner);
            if(mapping) {
                mapParts(p,alias,nested,readonly,access);
                return;
            }
            Pos at=p.at()==null?Pos.ZERO:pos(value(p.at()));
            var opt=p.options();
            Pos offset=at;
            String relativeTo=null;
            if (opt.containsKey("relative")) {
                String name=ref(opt.get("relative"));
                Piece relative=pieces.get(name);
                if(relative==null)throw error(p,"INSTANCE",name);
                relativeTo=name;
                at=relative.transform.at(arrangements.get(name).pin()).add(relative.transform.vector(offset));
            }
            String label=opt.containsKey("anchor")?ref(opt.get("anchor")):null;
            Pos pin=label==null?nested.anchor:nested.named.get(label);
            if(pin==null && !nested.unresolved)throw error(p,"ANCHOR",label);
            if(pin==null)pin=nested.anchor;
            var request=new Orientation(label,opt.containsKey("up")?String.valueOf(value(opt.get("up"))):null,
                    opt.containsKey("forward")?String.valueOf(value(opt.get("forward"))):null,
                    opt.containsKey("mirror")?definitions.text(opt.get("mirror")).replace("\"",""):null,
                    opt.containsKey("rotate")?Math.floorMod(integer(value(opt.get("rotate"))),360):0,readonly);
            orientations.put(alias,request);
            var transform=orientation(nested,p,request,pin,at);
            String dockFixed=null,dockLocal=null;
            if(opt.get("dock") instanceof Tuple pair && pair.items().size()==2) {
                dockFixed=ref(pair.items().getFirst());
                dockLocal=ref(pair.items().getLast());
            } else if(opt.containsKey("dock"))dockFixed=ref(opt.get("dock"));
            var within=opt.containsKey("within")?(Region)value(opt.get("within")):null;
            var inside=opt.containsKey("in")?(Region)value(opt.get("in")):null;
            int[] turns=null;
            if(opt.containsKey("rotations")) {
                Expr allowed=opt.get("rotations");
                if(!(value(allowed) instanceof List<?> choices) || choices.isEmpty())throw error(allowed,"ROTATIONS","需要允许的姿态列表");
                turns=new int[choices.size()];
                for(int i=0;i<turns.length;i++) {
                    Object choice=choices.get(i);
                    try {
                        if(choice instanceof List<?> pair && pair.size()==2) {
                            turns[i]=Layout.rotation(String.valueOf(pair.getFirst()),String.valueOf(pair.getLast()));
                        } else {
                            int degrees=integer(choice);
                            if(degrees%90!=0)throw new IllegalArgumentException("水平旋转角度须为 90 度的整数倍");
                            turns[i]=Math.floorMod(degrees,360);
                        }
                    } catch(IllegalArgumentException ex) { throw error(allowed,"ROTATIONS",ex.getMessage()); }
                }
            }
            boolean deferred=!p.mode().equals("fixed")||dockFixed!=null||turns!=null||
                    relativeTo!=null&&(arrangements.get(relativeTo).deferred()||pieces.get(relativeTo).frame.unresolved);
            arrangements.put(alias,new Arrangement(pin,relativeTo,offset,within,inside,turns,dockFixed,dockLocal,deferred));
            var mapped=singlePartition(nested,p,transform,pin);
            var piece=new Piece(nested,transform,part,p,mapped);
            if (pieces.putIfAbsent(alias,piece)!=null) throw error(p,"DUPLICATE_INSTANCE",alias);
            var placement=Json.obj("instance",owner,"parent",path,"part",part,"anchor",pin,"transform",transform,
                    "mode",p.mode(),"source",p.span(),"indices",activeIndices,"access",access,"readonly",readonly);
            var check=obligation(p,"placement","LAYOUT");
            check.addProperty("target",owner);
            check.addProperty("mode",p.mode());
            check.addProperty("readonly",readonly);
            check.add("orientation",Json.GSON.toJsonTree(request));
            check.add("arrangement",Json.GSON.toJsonTree(arrangements.get(alias)));
            placement.add("obligation",check.get("id"));
            if(element!=null)placement.addProperty("arraySource",element.qualified());
            placements.add(placement);
            projectPorts(alias,piece,readonly);
            if(deferred)layout=true;
            if(nested.unresolved) { unresolved=true; return; }
            if(!deferred)mergeFixed(alias,piece,inside);
        }

        Map<String,PartPose> singlePartition(Frame nested,Place declaration,Transform pose,Pos pin) {
            if(nested.assembly.partitions.isEmpty())return Map.of();
            var source=nested.assembly.partitions.entrySet().iterator().next();
            var local=assembly.local(part);
            String required=source.getValue().dimension;
            if(required!=null) {
                if(local.dimension!=null && !required.equals(local.dimension))
                    throw error(declaration,"PART_DIMENSION",nested.path+" 要求 "+required+"，目标 "+part+" 为 "+local.dimension);
                local.dimension=required;
                if(path.isEmpty())dimensions.put(part,required);
            }
            if(source.getKey().equals(part))return Map.of();
            return Map.of(source.getKey(),new PartPose(part,pose,"fixed",pin,declaration.span()));
        }

        void mapParts(Place declaration,String alias,Frame nested,boolean readonly,String access) {
            var links=new LinkedHashMap<String,PartPose>();
            for(var expression:((ArrayLiteral)declaration.options().get("parts")).items()) {
                var mapping=(Call)expression;
                String mode=key(mapping.callee());
                var args=mapping.args();
                String source=key(args.getFirst().value()),target=key(args.get(1).value());
                var spec=nested.assembly.partitions.get(source);
                if(spec==null)throw error(expression,"PART_MAPPING","未公开分区 "+source);
                if(links.containsKey(source))throw error(expression,"DUPLICATE_PART","重复映射 "+source);
                Transform pose=Transform.IDENTITY;
                Pos pin=spec.anchor;
                if(mode.equals("as")) {
                    if(assembly.partitions.putIfAbsent(target,spec.exposed(expression.span()))!=null)
                        throw error(expression,"DUPLICATE_PART","挂载名重复 "+target);
                    if(path.isEmpty() && spec.dimension!=null)dimensions.put(target,spec.dimension);
                } else {
                    var destination=assembly.partitions.get(target);
                    if(destination==null || !destination.declared)
                        throw error(expression,"PART_MAPPING","into 目标需为本层已声明的分区 "+target);
                    if(spec.dimension!=null && !spec.dimension.equals(destination.dimension))
                        throw error(expression,"PART_DIMENSION",source+" "+spec.dimension+" 不能并入 "+target+" "+destination.dimension);
                    var options=new LinkedHashMap<String,Expr>();
                    for(var arg:args.subList(2,args.size()))options.put(arg.name(),arg.value());
                    if(options.containsKey("anchor")) {
                        String label=key(options.get("anchor"));
                        pin=spec.named.get(label);
                        if(pin==null)throw error(options.get("anchor"),"ANCHOR",source+"."+label);
                    }
                    var at=pos(value(options.get("at")));
                    try {
                        pose=Transform.placement(pin,at,
                                options.containsKey("up")?String.valueOf(value(options.get("up"))):null,
                                options.containsKey("forward")?String.valueOf(value(options.get("forward"))):null,
                                options.containsKey("mirror")?key(options.get("mirror")):null);
                    } catch(IllegalArgumentException ex) { throw error(expression,"ORIENTATION",ex.getMessage()); }
                }
                links.put(source,new PartPose(target,pose,mode,pin,expression.span()));
                var check=obligation(expression,"placement","LAYOUT");
                check.addProperty("target",nested.path);
                check.addProperty("mode",mode);
                check.addProperty("readonly",readonly);
                check.addProperty("part",target);
                check.addProperty("sourcePart",source);
                check.add("transform",Json.GSON.toJsonTree(pose));
                placements.add(Json.obj("instance",nested.path,"parent",path,"part",target,"sourcePart",source,
                        "anchor",pin,"transform",pose,"mode",mode,"source",expression.span(),"indices",activeIndices,
                        "access",access,"readonly",readonly,"obligation",check.get("id")));
            }
            var missing=new LinkedHashSet<>(nested.assembly.partitions.keySet());
            missing.removeAll(links.keySet());
            if(!missing.isEmpty())throw error(declaration,"PART_MAPPING","缺少分区 "+missing);
            var first=links.values().iterator().next();
            var piece=new Piece(nested,first.transform,first.destination,declaration,links);
            if(pieces.putIfAbsent(alias,piece)!=null)throw error(declaration,"DUPLICATE_INSTANCE",alias);
            orientations.put(alias,new Orientation(null,null,null,null,0,readonly));
            projectPorts(alias,piece,readonly);
            if(nested.unresolved)unresolved=true;
            else mergeFixed(alias,piece,null);
        }

        Transform orientation(Frame nested,Place p,Orientation request,Pos pin,Pos at) {
            boolean explicit=request.up!=null || request.forward!=null;
            Transform transform;
            try {
                transform=Transform.placement(pin,at,explicit?request.up:nested.up,
                        explicit?request.forward:nested.forward,request.mirror);
            } catch(IllegalArgumentException ex) {
                throw error(p,"ORIENTATION",nested.path+" "+ex.getMessage());
            }
            if(request.rotate==0)return transform;
            String toward=switch(request.rotate) {
                case 90 -> "-X"; case 180 -> "-Z"; case 270 -> "+X";
                default -> throw error(p,"ORIENTATION","旋转角度需要是 90 度的整数倍");
            };
            return Transform.placement(at,at,"+Y",toward,null).compose(transform);
        }

        void projectPorts(String alias,Piece piece,boolean readonly) {
            for(var t:piece.frame.ports.values()) {
                String name=child(alias,t.name());
                var pose=piece.pose(t.part());
                internal.put(name,new Blueprint.Port(name,t.direction(),t.type(),piece.destination(t.part()),
                        t.pos()==null?null:pose.at(t.pos()),t.face()==null?null:pose.direction(t.face()),
                        t.owner(),t.aggregate(),t.lane(),t.readonly()||readonly));
            }
        }

        void mergeFixed(String alias,Piece piece,Region requested) {
            Frame nested=piece.frame;
            var source=piece.placement;
            var boxes=nested.entities.isEmpty()?nested.occupied:nested.structural;
            var bounds=new LinkedHashMap<String,Region>();
            boxes.forEach((name,area)->bounds.merge(piece.destination(name),area.transform(piece.pose(name)),Region::union));
            var sweeps=new LinkedHashMap<String,Region>();
            nested.running.forEach((id,area)->sweeps.merge(piece.destination(id),area.transform(piece.pose(id)),Region::union));
            var movedEntities=new ArrayList<JsonObject>();
            for(var entity:nested.entities) {
                String name=entity.get("part").getAsString();
                var moved=SpatialRules.transformEntity(entity,piece.pose(name));
                moved.addProperty("part",piece.destination(name));
                movedEntities.add(moved);
            }
            if(requested!=null) {
                Region placed=Assembly.fixedSlice(piece,piece.part);
                for(var entity:movedEntities)if(entity.get("part").getAsString().equals(piece.part))
                    placed=placed.union(SpatialRules.entityBounds(entity));
                for(var cell:nested.cells.values()) {
                    Pos at=piece.pose(cell.part()).at(cell.pos());
                    if(!requested.contains(at))throw error(source,"BOUNDS",nested.path+" "+at.key());
                }
                if(placed.isEmpty() && nested.cells.isEmpty())throw error(source,"NO_PHYSICAL_SIZE",nested.path);
                var outside=placed.subtract(requested);
                if(!outside.isEmpty())throw error(source,"BOUNDS",nested.path+" "+outside.min().key());
                var strokes=sweeps.getOrDefault(piece.part,Region.EMPTY).subtract(requested);
                if(!strokes.isEmpty())throw error(source,"MOTION_BOUNDS",nested.path+" "+strokes.min().key());
            }
            var writes=new LinkedHashMap<Address,Assembly.Moved>();
            for(var original:nested.cells.values()) {
                String name=original.part();
                var moved=nested.assembly.transform(profile,this,original,piece.pose(name),piece.destination(name),source);
                var cell=moved.cell();
                var address=new Address(cell.part(),cell.pos());
                var current=writes.containsKey(address)?writes.get(address).cell():cells.get(address);
                if(current!=null) {
                    if(current.owner().equals(cell.owner()))throw error(source,"CONFLICT",cell.part()+"/"+cell.pos().key());
                    assembly.overlaps.add(new Assembly.Overlap(moved,alias,source.span()));
                } else writes.put(address,moved);
            }
            for(var item:writes.entrySet()) {
                var next=item.getValue();
                put(next.cell(),false,source);
                if(next.placement()!=null)assembly.poses.put(item.getKey(),next.placement());
                inheritedCells.put(item.getKey(),alias);
            }
            nested.probes.forEach((key,origin)->probes.putIfAbsent(
                    new Address(piece.destination(key.part),piece.pose(key.part).at(key.pos)),origin));
            bounds.forEach(this::occupy);
            sweeps.forEach((name,area)->running.merge(name,area,Region::union));
            for(var obj:nested.blockEntities) {
                String name=obj.get("part").getAsString();
                var n=SpatialRules.transformBlockEntity(obj,piece.pose(name));
                n.addProperty("part",piece.destination(name));
                blockEntities.add(n);
                inheritedObjects.add(n);
            }
            entities.addAll(movedEntities);
            inheritedObjects.addAll(movedEntities);
            assembly.inherit(nested.assembly,piece);
        }

        void occupy(String id,Region area) {
            if(!area.isEmpty())occupied.merge(id,area,Region::union);
        }

        Map<String,Source> rotatedSources(Map<String,Source> sources,Transform transform) {
            var rotated=new LinkedHashMap<String,Source>();
            for(var entry:sources.entrySet()) {
                String field=entry.getKey();
                if(Set.of("north","east","south","west","up","down").contains(field)) {
                    field=switch(transform.direction(field)) {
                        case "+X" -> "east"; case "-X" -> "west";
                        case "+Y" -> "up"; case "-Y" -> "down";
                        case "+Z" -> "south"; default -> "north";
                    };
                }
                rotated.put(field,entry.getValue());
            }
            return rotated;
        }
        String policyName(Expr expr) {
            String name=key(expr);
            if(!Set.of("strict","sameOnly","replace").contains(name))throw error(expr,"POLICY",name);
            return name;
        }
        boolean permitted(Cell cell,Cell current,boolean replace) {
            if(current==null)return true;
            boolean same=current.owner().equals(cell.owner());
            if(replace)return same && !current.block().equals(Blueprint.RESERVED);
            if(current.block().equals(Blueprint.AIR) && cell.block().equals(Blueprint.AIR))return true;
            if(writePolicy.equals("sameOnly") && same && current.material()
                    && current.block().equals(cell.block()) && current.state().equals(cell.state())) {
                return SpatialRules.shareable(profile,current);
            }
            return writePolicy.equals("replace") && (same||current.owner().equals(permittedOwner))
                    && !current.block().equals(Blueprint.RESERVED);
        }
        void checkWrite(Cell proposed,boolean replace,Node point) {
            var address=new Address(proposed.part(),proposed.pos());
            Cell old=cells.get(address);
            // A shared owner does not authorize the selected circuit to erase fixed cells, or vice versa.
            boolean eraseCircuit=old!=null && circuitSites!=null && circuitSites.contains(address)
                    && (replace || writePolicy.equals("replace"));
            boolean shared=old!=null && assembly.coOwners.getOrDefault(address,Set.of()).size()>1
                    && (replace || writePolicy.equals("replace"));
            if(eraseCircuit || shared || !permitted(proposed,old,replace)) {
                Source source=old.origin();
                String existing=old.owner().isEmpty()?definitions.name(decl):old.owner();
                String owner=proposed.owner().isEmpty()?definitions.name(decl):proposed.owner();
                String reference=source==null?existing:source.file()+":"+source.line()+":"+source.column()+" "+existing;
                throw error(point,"CONFLICT",proposed.part()+"/"+proposed.pos().key()+" "+owner+" 与 "+reference+" 冲突");
            }
            if(old!=null && (replace || writePolicy.equals("replace"))
                    && !(point instanceof Block edit && edit.kind().equals("patch"))) {
                for(var attachment:blockEntities) {
                    if(!old.part().equals(attachment.get("part").getAsString())
                            || !old.pos().equals(Json.GSON.fromJson(attachment.get("pos"),Pos.class)))continue;
                    var origin=Json.GSON.fromJson(attachment.get("source"),Source.class);
                    String at=origin==null?old.owner():origin.file()+":"+origin.line()+":"+origin.column();
                    String reason=attachment.has("inventory")?"声明初装":"声明方块实体配置";
                    if(attachment.has("inventorySource")) {
                        var load=Json.GSON.fromJson(attachment.get("inventorySource"),Source.class);
                        reason="声明方块实体配置，并在 "+load.file()+":"+load.line()+":"+load.column()+" 声明初装";
                    }
                    throw error(point,"ATTACHED_INVENTORY",old.part()+"/"+old.pos().key()+" 已在 "+at+" "+reason+
                            "。整体替换前请撤去旧声明，或将声明改到新持有者之后");
                }
                var probe=probes.get(address);
                if(probe!=null)throw error(point,"ATTACHED_BINDING",old.part()+"/"+old.pos().key()+
                        " 已在 "+probe.file()+":"+probe.line()+":"+probe.column()+" 绑定 "+probe.path()+
                        "，整体替换会使原绑定失效");
                for(var contact:internal.entrySet()) {
                    var port=contact.getValue();
                    if(!address.part().equals(port.part()) || !address.pos().equals(port.pos()))continue;
                    String base=containingPiece(contact.getKey());
                    var origin=base==null?null:pieces.get(base).placement.span();
                    String at=origin==null?port.owner():origin.file()+":"+origin.line()+":"+origin.column();
                    throw error(point,"ATTACHED_BINDING",address.part()+"/"+address.pos().key()+
                            " 已在 "+at+" 绑定端口 "+contact.getKey());
                }
                for(var contact:contactSites.entrySet()) {
                    var port=ports.get(contact.getKey());
                    if(port==null || !address.part().equals(port.part()) || !address.pos().equals(port.pos()))continue;
                    var origin=contact.getValue().span();
                    throw error(point,"ATTACHED_BINDING",address.part()+"/"+address.pos().key()+
                            " 已在 "+origin.file()+":"+origin.line()+":"+origin.column()+" 绑定端口 "+contact.getKey());
                }
            }
        }
        void put(Cell cell, boolean replace, Node where) {
            budget.spend(WorkBudget.Kind.REGION,"write "+cell.part()+"/"+cell.pos().key());
            checkWrite(cell,replace,where);
            commitCell(cell,replace);
        }

        // The Region iterator is a disjoint set. Stage all cells against the same map,
        // including any slot, probe and ownership checks, before changing the first cell.
        void batch(Region targets,boolean replace,Node where,java.util.function.Function<Pos,Cell> build) {
            if(targets.isEmpty())return;
            var planned=new ArrayList<Cell>();
            for(var p:targets) {
                budget.spend(WorkBudget.Kind.REGION,"write "+part+"/"+p.key());
                var cell=build.apply(p);
                checkWrite(cell,replace,where);
                planned.add(cell);
            }
            planned.forEach(cell->commitCell(cell,replace));
        }

        void commitCell(Cell cell,boolean replace) {
            Address key=new Address(cell.part(),cell.pos());
            Cell current=cells.get(key);
            if(current!=null && !replace && (writePolicy.equals("sameOnly") || cell.block().equals(Blueprint.AIR)
                    && current.block().equals(Blueprint.AIR))) {
                if(!metadata.has("shared"))metadata.add("shared",new JsonArray());
                metadata.getAsJsonArray("shared").add(Json.obj("part",cell.part(),"pos",cell.pos(),"owners",List.of(current.owner(),cell.owner()),
                        "sources",List.of(current.sources(),cell.sources())));
                return;
            }
            assembly.poses.remove(key);
            cells.put(key,cell);
            var p=cell.pos();
            if(!occupied.containsKey(cell.part())||!occupied.get(cell.part()).contains(p)) {
                Region prev=occupied.get(cell.part());
                if(prev==null)occupy(cell.part(),Region.box(p,p));
                else {
                    Pos low=prev.min(),high=prev.max();
                    occupied.put(cell.part(),Region.box(new Pos(Math.min(p.x(),low.x()),Math.min(p.y(),low.y()),Math.min(p.z(),low.z())),
                            new Pos(Math.max(p.x(),high.x()),Math.max(p.y(),high.y()),Math.max(p.z(),high.z()))));
                }
            }
        }

        Material material(Expr expr,String owner) {
            String id;
            JsonObject data=null;
            Map<String,String> settings=new LinkedHashMap<>();
            Map<String,Source> sources=new LinkedHashMap<>();
            if(expr instanceof Call c && key(c).equals("repeater")) {
                sources.put("block",direct(expr,owner,"assign"));
                id="minecraft:repeater";
                var args=new LinkedHashMap<String,Object>();
                int i=0;
                for(var a:c.args()) {
                    String k=a.name()==null?List.of("output","delay").get(i++):a.name();
                    if(!Set.of("output","delay").contains(k)||args.put(k,value(a.value()))!=null)throw error(a,"ARGUMENT",k);
                    sources.put(k.equals("output")?"facing":"delay",trace(a.value(),k));
                }
                int delay=repeaterDelay(c,owner,args.getOrDefault("delay",duration(2)),sources.get("delay"));
                try { settings.putAll(profile.repeater((String)args.getOrDefault("output","+X"),delay)); }
                catch(IllegalArgumentException ex) { throw stateError(expr,owner,ex); }
            } else if(expr instanceof Call c && Set.of("block","blockState","fluid").contains(key(c))) {
                id=(String)value(c.args().getFirst().value());
                sources.put("block",trace(c.args().getFirst().value(),owner,"block"));
                for(Arg a:c.args().subList(1,c.args().size())) {
                    var setting=value(a.value());
                    if("state".equals(a.name()) && setting instanceof Map<?,?> entries) {
                        var origin=trace(a.value(),owner,"state");
                        for(var entry:entries.entrySet()) {
                            String prop=entry.getKey().toString();
                            if(settings.putIfAbsent(prop,String.valueOf(entry.getValue()))!=null)throw error(a,"PROPERTY","重复属性 "+prop);
                            sources.put(prop,origin);
                        }
                    } else {
                        if(a.name()==null || settings.put(a.name(),String.valueOf(setting))!=null)
                            throw error(a,"PROPERTY","需要唯一的属性名");
                        sources.put(a.name(),trace(a.value(),a.name()));
                    }
                }
            } else {
                Object v=value(expr);
                var site=trace(expr,owner,"assign");
                sources.put("block",site);
                if(v instanceof String name)id=name;
                else if(v instanceof Eval.Struct typed && Set.of("BlockState","BlockEntity","Fluid").contains(typed.type())) {
                    ResourceValues.check(profile,typed.type(),typed,expr);
                    id=ResourceValues.name(typed);
                    settings.putAll(ResourceValues.state(typed));
                    settings.keySet().forEach(k->sources.put(k,site));
                    if(typed.type().equals("BlockEntity"))data=ResourceValues.data(typed);
                } else throw error(expr,"BLOCK","需要方块、状态、方块实体或流体");
            }
            if(expr instanceof Call call && key(call).equals("fluid") && !profile.registry("minecraft:fluid").contains(id))
                throw error(expr,"RESOURCE","未知流体 "+id);
            return new Material(id,blockState(id,settings,owner,expr),sources,data);
        }

        int repeaterDelay(Node where,String owner,Object value,Source origin) {
            String effective=String.valueOf(value);
            try {
                int gt=ticks(value);
                if(gt%2==0) {
                    if(gt>=2 && gt<=8)return gt/2;
                    effective=gt/2+"rt";
                }
            } catch(IllegalArgumentException ex) {
                if(!isTime(value))throw ex;
            }
            String instance=owner.isEmpty()?definitions.name(decl):owner;
            String at=origin==null?"":"，实参来源 "+origin.file()+":"+origin.line()+":"+origin.column();
            throw error(where,"DELAY","中继器只支持 1rt 到 4rt 的整档延时，实例 "+instance+" 收到 "+effective+at)
                    .withArgument(origin,effective,instance);
        }

        SyntaxError stateError(Node where,String owner,IllegalArgumentException cause) {
            String instance=owner.isEmpty()?definitions.name(decl):owner;
            String definition=definitions.canonicalName(decl);
            if(definition.startsWith("$local$"))definition=definitions.name(decl);
            else if(definition.startsWith("$"))definition=definition.substring(1).replace('$','/');
            return error(where,"BLOCK_STATE","定义 "+definition+"，实例 "+instance+"，"+cause.getMessage());
        }

        Map<String,String> blockState(String id,Map<String,String> state,String owner,Node where) {
            try { return profile.block(id,state); }
            catch(IllegalArgumentException ex) { throw stateError(where,owner,ex); }
        }

        void requireSupported(Cell cell,Node where) {
            if(!cell.material())return;
            try {
                for(String operation:List.of("support","behavior")) {
                    if(profile.rule(cell.block(),operation)==TargetProfile.Rule.UNSUPPORTED)
                        throw error(where,"UNSUPPORTED_RULE","自动生成 "+cell.owner()+" 不能假定 "+cell.block()+"."+operation+" 成立");
                }
            } catch(SyntaxError ex) { throw ex; }
            catch(IllegalArgumentException ex) { throw stateError(where,cell.owner(),ex); }
        }

        void selected(Selection selection,String intent) {
            if(currentOperation==null || currentOperation.has("region"))return;
            currentOperation.addProperty("owner",selection.owner);
            currentOperation.addProperty("intent",intent);
            currentOperation.add("region",Json.GSON.toJsonTree(selection.cells));
        }

        void write(Selection selection,Expr value,Node point,boolean replace) {
            assembly.ordinary(part,point);
            var mat=material(value,selection.owner());
            selected(selection,replace?"override":"write");
            if(currentOperation!=null) {
                currentOperation.addProperty("block",mat.id);
                currentOperation.add("state",Json.GSON.toJsonTree(mat.state));
            }
            batch(selection.cells(),replace,point,p->new Cell(part,p,mat.id,mat.state,selection.owner(),mat.sources));
            if(mat.data!=null)for(var p:selection.cells())blockEntities.add(Json.obj(
                    "id",mat.id,"part",part,"pos",p,"nbt",mat.data.deepCopy(),"owner",selection.owner(),
                    "source",mat.sources.get("block")));
        }

        void block(Block block) {
            switch(block.kind()) {
                case "policy" -> {
                    String old=writePolicy,owner=permittedOwner;
                    try {
                        writePolicy=policyName(block.subject());
                        permittedOwner=null;
                        if(block.subject() instanceof Call call) {
                            if(call.args().size()!=1||!writePolicy.equals("replace"))throw error(call,"POLICY","replace(owner)");
                            String name=ref(call.args().getFirst().value());
                            Piece instance=resolvePiece(name,call,true,false);
                            if(instance==null)throw error(call,"UNKNOWN_OR_PRIVATE",name);
                            checkOpen(instance.frame.decl,call);
                            permittedOwner=instance.frame.path;
                        }
                        scoped(block.body(),null,null);
                    } finally {writePolicy=old;permittedOwner=owner;}
                }
                case "generate" -> scoped(block.body(),null,null);
                case "pub","readonly","private" -> {
                    Stmt target=block.body().getFirst();
                    if(target instanceof Place p)place(p,block.kind());
                    else if(target instanceof Binding b)bind(b,block.kind().equals("readonly"));
                    else if(target instanceof Port p)physicalPorts(p,block.kind().equals("readonly"));
                    else throw error(target,"ACCESS","访问修饰符需要实例或变量声明");
                }
                case "requires" -> {
                    var ids=new JsonArray();
                    var conditions=new JsonArray();
                    var predicates=new JsonArray();
                    var conditionSources=new JsonArray();
                    var capturedRegions=new JsonObject();
                    for(var condition:block.body())for(var stmt:InstallationRequirements.terms(condition,vars)) {
                        var dependency=InstallationRequirements.capture(stmt,this::value,vars);
                        if(dependency!=null) {
                            var check=obligation(stmt,"installation","LAYOUT");
                            check.add("dependency",dependency);
                            continue;
                        }
                        var check=obligation(stmt,"environment","WORLD");
                        ids.add(check.get("id"));
                        conditions.add(definitions.text(stmt));
                        conditionSources.add(Json.GSON.toJsonTree(stmt.span()));
                        predicates.add(SiteRequirements.lower(stmt,vars,eval,definitions,decl));
                        check.getAsJsonObject("captures").entrySet().forEach(entry->{
                            if(vars.get(entry.getKey()) instanceof Region area && !area.isEmpty())
                                capturedRegions.add(entry.getKey(),regionBounds(area,Transform.IDENTITY));
                        });
                    }
                    if(!ids.isEmpty())records("requires").add(Json.obj("instance",path,"part",part,"source",block.span(),
                            "conditions",conditions,"conditionSources",conditionSources,"obligations",ids,
                              "capturedRegions",capturedRegions,"predicates",predicates));
                }
                case "inventory" -> inventory(block);
                case "patch" -> {
                    Selection at=select(block.subject());
                    selected(at,"patch");
                    var unresolvedPoses=new LinkedHashMap<Address,Assembly.Placement>();
                    batch(at.cells(),true,block,p->{
                        Cell current=cells.get(new Address(part,p));
                        if(current==null || !current.material() || !current.owner().equals(at.owner()))
                            throw error(block,"PATCH_TARGET",part+"/"+p.key());
                        var settings=new LinkedHashMap<>(current.state());
                        var sources=new LinkedHashMap<>(current.sources());
                        for(Stmt stmt:block.body()) {
                            if(!(stmt instanceof Assign a))throw error(stmt,"PATCH","需要属性赋值");
                            String prop=key(a.target());
                            Object v=value(a.value());
                            var input=trace(a.value(),"patch");
                            if(prop.equals("delay") && isTime(v)) {
                                if (current.block().equals("minecraft:repeater")) v=repeaterDelay(stmt,at.owner(),v,input);
                                else {
                                    int delay=ticks(v);
                                    if(delay%2!=0)throw error(stmt,"DELAY","延时不能为半档");
                                    v=delay/2;
                                }
                            }
                            settings.put(prop,String.valueOf(v));
                            sources.put(prop,input);
                        }
                        var edited=new Cell(part,p,current.block(),blockState(current.block(),settings,at.owner(),block),at.owner(),sources);
                        var address=new Address(part,p);
                        var pending=assembly.poses.get(address);
                        if(pending==null || pending.pending()==null)return edited;
                        // A sideways state that cannot yet be rendered still has its original basis.
                        // Keep it across attribute edits and reconsider the installation after outer turns.
                        var projected=Assembly.orient(profile,edited,pending.transform(),null,pending.source());
                        if(projected.placement()!=null)unresolvedPoses.put(address,projected.placement());
                        return new Cell(part,p,current.block(),projected.current(),at.owner(),sources);
                    });
                    assembly.poses.putAll(unresolvedPoses);
                }
                case "weighted","pareto" -> ranking(block);
                default -> throw error(block,"PHASE",block.kind());
            }
        }

        JsonObject stack(Expr expression,String owner,Map<String,Source> origins) {
            Object item=value(expression);
            if(!(item instanceof Eval.Struct record) || !record.type().equals("ItemStack"))
                throw error(expression,"SLOT","需要 ItemStack");
            var row=Json.GSON.toJsonTree(record.fields()).getAsJsonObject();
            if(expression instanceof Call constructor && key(constructor).equals("stack")) {
                var args=constructor.args();
                origins.put("id",trace(args.get(0).value(),owner,"item"));
                origins.put("count",trace(args.get(1).value(),owner,"count"));
                for(var arg:args.subList(2,args.size())) {
                    String component=arg.name().contains(":")?arg.name():"minecraft:"+arg.name();
                    origins.put(component,trace(arg.value(),owner,"component"));
                }
            } else {
                var origin=trace(expression,owner,"stack");
                origins.put("id",origin);
                origins.put("count",origin);
                for(var key:row.getAsJsonObject("components").keySet())origins.put(key,origin);
            }
            return row;
        }

        void inventory(Block b) {
            JsonObject holder;
            String id,owner,location;
            boolean entity=stored(b.subject(),vars) instanceof JsonObject object && object.has("name") && object.has("nbt");
            if(entity) {
                holder=(JsonObject)stored(b.subject(),vars);
                id=holder.get("id").getAsString();
                owner=location=holder.get("name").getAsString();
                if(!part.equals(holder.get("part").getAsString()))throw error(b,"PART_REQUIRED",location);
                if(holder.has("inventory"))throw error(b,"DUPLICATE_INVENTORY",location);
                if(currentOperation!=null)currentOperation.addProperty("entityName",location);
            } else {
                var sel=select(b.subject());
                selected(sel,"inventory");
                if(sel.cells().size()!=1)throw error(b,"INVENTORY","需要一个容器");
                var p=sel.cells().min();
                Cell c=cells.get(new Address(part,p));
                if(c==null || !c.material() || !profile.blockInfo(c.block()).blockEntity())throw error(b,"CONTAINER",p.key());
                if(!c.owner().equals(sel.owner()))throw error(b,"OWNERSHIP",p.key()+" 属于 "+c.owner()+"，请通过有写权的实例装载");
                id=c.block();owner=c.owner();location=part+"/"+p.key();
                holder=null;
                for(var old:blockEntities)if(old.get("part").getAsString().equals(part)&&Json.GSON.fromJson(old.get("pos"),Pos.class).equals(p)) {
                    if(old.has("inventory"))throw error(b,"DUPLICATE_INVENTORY",location);
                    holder=old;
                }
                if(holder==null) {
                    holder=Json.obj("id",id,"pos",p,"part",part,"nbt",Json.obj(),
                            "owner",owner,"source",source(b,owner,"inventory"));
                    blockEntities.add(holder);
                } else holder.add("inventorySource",Json.GSON.toJsonTree(source(b,owner,"inventory")));
            }
            int capacity=InventoryRules.capacity(id);
            if(capacity<0)throw error(b,"INVENTORY","未适配容器 "+id);
            var used=new LinkedHashMap<Integer,Span>();
            var inventory=new JsonArray();
            var slotSources=new JsonArray();
            var clear=new JsonArray();
            var retain=new JsonArray();
            for(var stmt:b.body()) {
                if(!(stmt instanceof Assign a && a.target() instanceof Index idx && key(idx.target()).equals("slot")
                        && idx.indices().size()==1))throw error(stmt,"SLOT","需要 slot[i] = stack(item,count)、emptySlot 或 keepExisting");
                int slot=integer(value(idx.indices().getFirst()));
                var prior=used.putIfAbsent(slot,stmt.span());
                if(prior!=null)throw error(stmt,"DUPLICATE_SLOT",location+" slot "+slot+" 在 "+prior.location()+" 已赋值");
                if(slot<0 || slot>=capacity)
                    throw error(stmt,"INVENTORY_RANGE",location+" slot "+slot+" 超出 0.."+(capacity-1));
                var origins=new LinkedHashMap<String,Source>();
                origins.put("slot",trace(idx.indices().getFirst(),owner,"slot"));
                var trace=Json.obj("slot",slot,"source",source(stmt,owner,"slot"),"indices",activeIndices,"owner",owner);
                if(a.value() instanceof Name n && Set.of("emptySlot","keepExisting").contains(n.name())) {
                    trace.addProperty("intent",n.name());
                    if(n.name().equals("emptySlot"))clear.add(slot);
                    else {
                        retain.add(slot);
                        var check=obligation(stmt,"keepExisting","WORLD");
                        check.addProperty("scope","IMPLEMENTATION");
                        check.addProperty("holderId",id);
                        check.addProperty("owner",owner);
                        check.addProperty("slot",slot);
                        if(entity)check.addProperty("entityName",location);
                        trace.add("obligation",check.get("id"));
                        records("pendingChecks").add(check);
                    }
                } else {
                    var row=stack(a.value(),owner,origins);
                    try { InventoryRules.validate(profile,id,slot,row); }
                    catch(IllegalArgumentException ex) {throw error(stmt,"INVENTORY_RANGE",location+" slot "+slot+": "+ex.getMessage());}
                    row.addProperty("slot",slot);
                    inventory.add(row);
                    trace.addProperty("intent","stack");
                }
                trace.add("sources",Json.GSON.toJsonTree(origins));
                slotSources.add(trace);
            }
            holder.add("initialization",Json.obj("default","new","capacity",capacity,"emptySlots",clear,"keepExisting",retain));
            holder.add("inventory",inventory);
            holder.add("slotSources",slotSources);

        }

        void entity(Binding b) {
            assembly.ordinary(part,b);
            if(!(b.value() instanceof Call spawn && key(spawn).equals("spawn")))throw error(b,"ENTITY","需要 spawn(...)");
            String id=(String)value(spawn.args().getFirst().value());
            if(!profile.entities().contains(id))throw error(b,"ENTITY_TYPE",id);
            var params=new LinkedHashMap<String,Object>();
            var origins=new LinkedHashMap<String,Source>();
            String suffix=b.name()+String.join("",iterations);
            var localName=child(path,assembly.insidePart?part+"."+suffix:suffix);
            String label=localName;
            var names=new HashSet<String>();
            for(var existing:entities)names.add(existing.get("name").getAsString());
            for(int i=2;names.contains(label);i++)label=localName+"@"+i;
            origins.put("id",trace(spawn.args().getFirst().value(),"entity.id"));
            for(var a:spawn.args().subList(1,spawn.args().size())) {
                var name=a.name();
                if(name==null)throw error(a,"ENTITY_ATTRIBUTE","实体属性须具名");
                if(Set.of("UUID","UUIDMost","UUIDLeast","uuid","Pos","Motion","Rotation","Items","inventory","id").contains(name))
                    throw error(a,"ENTITY_ATTRIBUTE","请使用 at、velocity、yaw、pitch 或单独的 inventory 声明，不能指定 "+name);
                if(Set.of("Item","item","stack").contains(name)) {
                    if(!id.equals("minecraft:item") || params.containsKey("Item"))
                        throw error(a,"ENTITY_ITEM","掉落物只携带一个物品堆");
                    var itemOrigins=new LinkedHashMap<String,Source>();
                    var item=stack(a.value(),label,itemOrigins);
                    itemOrigins.forEach((field,site)->origins.put("Item."+field,site));
                    try { SpatialRules.validateInventory(profile,item.get("id").getAsString(),item.get("count").getAsInt(),
                            item.getAsJsonObject("components")); }
                    catch(IllegalArgumentException ex) {throw error(a,"INVENTORY_RANGE",label+" "+ex.getMessage());}
                    params.put("Item",item);
                    name="Item";
                } else {
                    if(params.containsKey(name))throw error(a,"ENTITY_ATTRIBUTE","重复设置 "+name);
                    params.put(name,value(a.value()));
                }
                origins.put(name,trace(a.value(),"entity."+name));
            }
            if(id.equals("minecraft:item") && !params.containsKey("Item"))throw error(b,"ENTITY_ITEM","请为掉落物提供 item = stack(...)");
            var at=params.remove("at");
            if(at==null)throw error(b,"ENTITY_POSITION",id);
            Eval.Point p;
            if(at instanceof Eval.Point point)p=point;
            else {
                Pos cell=pos(at);
                p=new Eval.Point(cell.x()+.5,cell.y(),cell.z()+.5);
            }
            boolean explicit=params.containsKey("width") || params.containsKey("height");
            var shape=profile.entityShape(id).orElse(null);
            double width,height;
            if(explicit) {
                if(!(params.remove("width") instanceof Number w) || !(params.remove("height") instanceof Number h)
                        || !Double.isFinite(w.doubleValue()) || !Double.isFinite(h.doubleValue())
                        || w.doubleValue()<=0 || h.doubleValue()<=0)throw error(b,"SHAPE","保守包围盒需要正宽度和高度");
                width=w.doubleValue();height=h.doubleValue();
            } else if(shape!=null) {
                width=shape.width();
                height=shape.height();
            } else throw error(b,"SHAPE","未适配实体需要声明 width 与 height");
            Integer size=null;
            if(Set.of("minecraft:slime","minecraft:magma_cube").contains(id) && params.containsKey("size")) {
                size=integer(params.remove("size"));
                if(size<=0)throw error(b,"SHAPE","史莱姆的 size 须大于零");
                if(!explicit) { width*=size; height*=size; }
            }
            if(explicit && shape!=null && (!shape.variable() || size!=null)) {
                double scale=size==null?1:size;
                double actualWidth=shape.width()*scale,actualHeight=shape.height()*scale;
                if((float)width<(float)actualWidth || (float)height<(float)actualHeight)
                    throw error(b,"SHAPE",id+" 保守包围盒小于档案尺寸 "+actualWidth+" × "+actualHeight);
                width=Math.max(width,actualWidth);
                height=Math.max(height,actualHeight);
            }
            for(var angle:List.of("yaw","pitch"))if(params.containsKey(angle) && !(params.get(angle) instanceof Number))
                throw error(b,"ENTITY_ATTRIBUTE",angle+" 需要数字");
            var obj=Json.obj("part",part,"name",label,"id",id,"pos",p,"nbt",params,"width",width,"height",height,
                    "owner",path,"indices",activeIndices,"source",source(b,label,"entity"),"sources",origins);
            if(size!=null)obj.addProperty("size",size);
            for(var field:List.of("travel","clearance"))if(params.containsKey(field)) {
                if(!(params.get(field) instanceof Region area) || area.isEmpty())throw error(b,"REGION",field+" 需要实际非空区域");
                obj.getAsJsonObject("nbt").remove(field);
                obj.add(field,Json.GSON.toJsonTree(area));
            }
            if(explicit || shape.variable()) {
                obj.addProperty("shape",explicit?"conservative":"defaultPose");
                var check=obligation(b,"entityShape","WORLD");
                check.addProperty("scope","IMPLEMENTATION");
                check.addProperty("entityName",label);
                check.addProperty("width",width);
                check.addProperty("height",height);
                records("pendingChecks").add(check);
            }
            entities.add(obj);
            vars.put(b.name(),obj);
        }

        Set<Decl> valueFunctions(String name) {
            functions.update(definitions,metadata.getAsJsonArray("originChains"));
            return functions.calledBy(argSources.get(name));
        }

        void requirement(Command c) {
            Expr cond=c.args().getFirst();
            if(cond instanceof Call call && call.callee() instanceof Name n &&
                    Set.of("sharedCell","replacesCell","sharedRegion").contains(n.name())) {
                var left=select(call.args().getFirst().value());
                var right=select(call.args().get(1).value());
                boolean dynamic=n.name().equals("sharedRegion");
                if(left.owner.equals(right.owner))throw error(call,"SHARING_OWNER","共享和替换需要两个独立所有者");
                if(!dynamic && (left.cells.size()!=1 || right.cells.size()!=1))
                    throw error(call,"SHARING_CELL","需要两处单格");
                if(dynamic && call.args().size()!=3)
                    throw error(call,"SHARING_GUARD","共享运行空间需用 when 提供互斥依据");
                var check=obligation(c,n.name(),dynamic?"WORLD":"LAYOUT");
                check.addProperty("left",left.owner);
                check.addProperty("right",right.owner);
                if(dynamic) {
                    var guard=call.args().get(2).value();
                    check.addProperty("guard",definitions.text(guard));
                    var condition=new DeferredPredicate(definitions,this,guard);
                    var evidence=new JsonObject();
                    if(!condition.deferred()) {
                        if(!condition.test())throw error(guard,"SHARING_GUARD","互斥条件为假");
                        evidence.addProperty("value",true);
                    }
                    condition.attach(evidence);
                    // Eligibility is distinct from proof of exclusive access during operation.
                    check.add("guardEvidence",evidence);
                    check.addProperty("status","UNKNOWN");
                    records("pendingChecks").add(check);
                }
                assembly.agreements.add(new Assembly.Consent(n.name(),part,left.owner,right.owner,
                        left.cells,right.cells,ownerPose(left.owner),ownerPose(right.owner),c.span(),check.get("id").getAsString()));
                return;
            }
            var predicate=new DeferredPredicate(definitions,this,cond);
            if(!predicate.deferred() && !predicate.test())
                throw error(cond,"NO_SOLUTION",path+" "+iterations+" 硬约束不满足");
            var check=obligation(c,predicate.directLatency()?"latency":"require",predicate.deferred()?predicate.rule():"STATIC");
            predicate.attach(check);
            if(predicate.directLatency()) {
                check.addProperty("protocolId","signal.edge.v1");
                if(!check.has("pairing"))check.addProperty("pairing","FIFO");
                check.add("lanes",Json.GSON.toJsonTree(List.of(check.get("destinationPath").getAsString())));
            }
            // A helper body can change the bound without moving the call site or changing any variable.
            if(predicate.offsetBinding()!=null) {
                var bind=predicate.offsetBinding();
                offsetBindings.add(()->{
                    bind.run();
                    check.add("part",check.getAsJsonArray("measurements").get(0).getAsJsonObject().get("part"));
                    check.addProperty("id",id("requirement",check.toString()));
                });
            } else check.addProperty("id",id("requirement",check.toString()));
            if(predicate.deferred())records("pendingChecks").add(check);
            else check.addProperty("value",true);
        }

        JsonObject objective(Expr expr,String direction) {
            var term=Json.obj("direction",direction,"objective",key(expr),"weight",1.0);
            if(expr instanceof Call aggregate && Set.of("sum","max").contains(key(expr)) && aggregate.args().size()==1) {
                term.addProperty("aggregate",key(expr));
                term.addProperty("objective",key(aggregate.args().getFirst().value()));
            }
            return term;
        }

        double objectiveScale(String metric,Expr expression) {
            Object raw=value(expression);
            var expected=switch(metric) {
                case "delay","latency","pulse","skew" -> new Numbers.Dimension(1,0,0,0,0);
                case "volume" -> new Numbers.Dimension(0,0,3,0,0);
                case "area","footprint" -> new Numbers.Dimension(0,0,2,0,0);
                case "wire","wireLength","height","transport" -> new Numbers.Dimension(0,0,1,0,0);
                case "materials","blocks","repeaters","excavation" -> new Numbers.Dimension(0,0,0,0,1);
                default -> new Numbers.Dimension(0,0,0,0,0);
            };
            double scale;
            if(raw instanceof Numbers.Quantity q && expected.equals(q.dimension()))
                scale=q.numerator().doubleValue()/q.denominator().doubleValue();
            else if(raw instanceof Number n && expected.game()==0)scale=n.doubleValue();
            else throw error(expression,"OBJECTIVE_SCALE",metric+" 参考尺度量纲不符，需要 "+expected.type());
            if(!Double.isFinite(scale) || scale<=0)throw error(expression,"OBJECTIVE_SCALE",metric+" 参考尺度须为有限正数");
            return scale;
        }

        void ranking(Block block) {
            var group=snapshot(block,block.kind());
            group.addProperty("kind",block.kind());
            var terms=new JsonArray();
            boolean weighted=block.kind().equals("weighted"),positive=false;
            for(var stmt:block.body()) {
                if(!(stmt instanceof Command c)||!Set.of("minimize","maximize").contains(c.kind()))
                    throw error(stmt,"OBJECTIVE","需要 minimize 或 maximize");
                var term=objective(c.args().getFirst(),c.kind());
                if(weighted) {
                    if(c.args().size()!=3)throw error(c,"OBJECTIVE","需要显式 weight 和 scale");
                    var weight=c.args().get(1);
                    if(!(value(weight) instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue()<0)
                        throw error(weight,"OBJECTIVE_WEIGHT","权重须为无量纲、有限非负数");
                    positive|=n.doubleValue()>0;
                    term.addProperty("weight",n.doubleValue());
                    term.addProperty("scale",objectiveScale(term.get("objective").getAsString(),c.args().get(2)));
                }
                terms.add(term);
            }
            if(weighted && !positive)throw error(block,"OBJECTIVE_WEIGHT","加权组至少一个权重须为正");
            group.add("terms",terms);
            rankings.add(group);
            records("preferences").add(group);
        }

        void supportFace(Command statement,Call call) {
            if(!Set.of("structure","redstone","component").contains(decl.kind()))
                throw error(statement,"SUPPORT_FACE","只有独测结构、红石体和元件可使用外接支撑");
            // When embedded the parent must supply real support, even with an identical child declaration.
            if(!standaloneTest)return;
            var first=call.args().getFirst();
            var second=call.args().getLast();
            boolean reversed="face".equals(first.name());
            var target=select((reversed?second:first).value(),false);
            if(target.cells().size()!=1)throw error(statement,"SUPPORT_FACE","外接支撑须指定一个安装格");
            Pos position=target.cells().min();
            Pos offset=Pos.dir(String.valueOf(value((reversed?first:second).value())));
            records("supportFaces").add(Json.obj("part",part,"pos",position,"face",offset.axis(),
                    "outside",position.add(offset),"source",statement.span()));
        }

        void command(Command c) {
            var args=c.args();
            switch(c.kind()) {
                case "require" -> requirement(c);
                case "expr" -> {
                    if(args.getFirst() instanceof Call call && key(call).equals("supportFace"))supportFace(c,call);
                    else throw error(c,"PHASE",c.kind());
                }
                case "prefer","minimize","maximize" -> {
                    goals.add(c);
                    var goal=snapshot(c,c.kind());
                    goal.addProperty("kind","priority");
                    var terms=new JsonArray();
                    terms.add(objective(c.args().getFirst(),c.name()==null?c.kind():c.name()));
                    goal.add("terms",terms);
                    records("preferences").add(goal);
                }
                case "fill" -> write(select(args.getFirst()),args.get(1),c,false);
                case "override" -> write(select(args.getFirst()),args.get(1),c,true);
                case "clear","reserve" -> {
                    var sel=select(args.getFirst());
                    selected(sel,c.kind());
                    String block=c.kind().equals("clear")?Blueprint.AIR:Blueprint.RESERVED;
                    var origin=direct(c,sel.owner(),c.kind());
                    assembly.ordinary(part,c);
                    batch(sel.cells(),false,c,p->new Cell(part,p,block,Map.of(),sel.owner(),Map.of("block",origin)));
                }
                case "replace" -> {
                    var sel=select(args.get(2));
                    selected(sel,"replace");
                    var pattern=material(args.getFirst(),sel.owner());
                    var matches=new ArrayList<Pos>();
                    for(var p:sel.cells()) {
                        budget.spend(WorkBudget.Kind.REGION,"inspect "+part+"/"+p.key());
                        Cell cell=cells.get(new Address(part,p));
                        if(cell!=null&&cell.block().equals(pattern.id())&&(args.getFirst() instanceof Member||pattern.state().equals(cell.state())))
                            matches.add(p);
                    }
                    if(!matches.isEmpty())write(new Selection(Region.of(matches),sel.owner()),args.get(1),c,true);
                }
                case "wire" -> {
                    if(wires.containsKey(c.name()))throw error(c,"DUPLICATE_WIRE",c.name());
                    String name=ref(args.getFirst(),vars,true);
                    var piece=resolvePiece(name,c,true,false);
                    if(piece==null&&!name.equals("self"))throw error(c,"UNKNOWN_OR_PRIVATE",name);
                    if(piece!=null && Set.of("component","machine").contains(piece.frame.decl.kind()))throw error(c,"PRIVATE",name);
                    if(readonlyPath(args.getFirst(),vars) || piece!=null && readOnlyOwner(piece.frame.path))
                        throw error(c,"READONLY","只读结构不能铺线 "+name);
                    var waypoints=((List<?>)value(args.get(1))).stream().map(Eval::pos).toList();
                    if(waypoints.isEmpty())throw error(c,"WIRE_EMPTY",c.name());
                    var pathPoints=new ArrayList<Pos>();
                    for(var p:waypoints) {
                        if(pathPoints.isEmpty()) {pathPoints.add(p);continue;}
                        var diff=p.sub(pathPoints.getLast());
                        int n=Math.abs(diff.x())+Math.abs(diff.y())+Math.abs(diff.z());
                        if(n==0)continue;
                        if(Math.max(Math.max(Math.abs(diff.x()),Math.abs(diff.y())),Math.abs(diff.z()))!=n)
                            throw error(c,"DIAGONAL",c.name()+" "+pathPoints.getLast().key()+" -> "+p.key()+" 需要轴向线段");
                        if(diff.y()!=0)throw error(c,"WIRE_VERTICAL",c.name()+" "+p.key()+" 竖直红石粉缺少支撑");
                        var step=new Pos(diff.x()/n,diff.y()/n,diff.z()/n);
                        for(int i=0;i<n;i++) {
                            budget.spend(WorkBudget.Kind.ROUTING,"wire "+child(path,c.name()));
                            pathPoints.add(pathPoints.getLast().add(step));
                        }
                    }
                    var points=new ArrayList<Pos>();
                    var wireOrigin=direct(c,child(path,c.name()),"wire");
                    for(var p:pathPoints) {
                        Pos at=piece==null?p:piece.transform.at(p);
                        String segment=c.name()+"["+points.size()+"] @ "+at.key();
                        if(points.size()>=15)throw error(c,"WIRE_STRENGTH",segment+" 从首格输入强度 15 到此已衰减为 0");
                        if(points.contains(at))throw error(c,"WIRE_SHORT",segment+" 线路折回到同一格");
                        if(piece!=null && piece.frame.size!=null&&!Region.fixed(piece.frame.size,piece.frame.origin).contains(p))
                            throw error(c,"BOUNDS",name+" "+p);
                        Cell support=cells.get(new Address(part,at.add(0,-1,0)));
                        if(support==null||!support.material()||support.block().equals("minecraft:redstone_wire"))
                            throw error(c,"SUPPORT",segment);
                        for(String dir:List.of("+X","-X","+Z","-Z")) {
                            Pos neighbor=at.add(Pos.dir(dir));
                            Cell other=cells.get(new Address(part,neighbor));
                            if(other==null || !other.block().equals("minecraft:redstone_wire"))continue;
                            if(!points.isEmpty() && points.getLast().equals(neighbor))continue;
                            var src=other.sources().get("block");
                            if(src!=null && src.reason().equals("wire"))
                                throw error(c,"WIRE_SHORT",segment+" 紧邻 "+other.owner()+" @ "+neighbor.key());
                        }
                        put(new Cell(part,at,"minecraft:redstone_wire",profile.block("minecraft:redstone_wire",Map.of()),child(path,c.name()),
                                Map.of("block",wireOrigin)),false,c);
                        points.add(at);
                    }
                    wires.put(c.name(),points);
                    networks.add(Json.obj("wire",c.name(),"points",points,"owner",path,"part",part,
                            "indices",activeIndices,"source",c.span(),"waypoints",waypoints,"on",name,
                            "minimumPower",1,"terminalPowerAtFullInput",16-points.size()));
                }
                default -> throw error(c,"PHASE",c.kind());
            }
        }

        Blueprint fragment(String name, Piece piece, Arrangement options, List<Cell> overrides,
                           Map<Pos,Assembly.Placement> bases) {
            Frame nested=piece.frame;
            var solids=nested.entities.isEmpty()?nested.occupied:nested.structural;
            String sourcePart=piece.mapping.isEmpty()?piece.part:piece.mapping.keySet().iterator().next();
            Region bound=solids.getOrDefault(sourcePart,Region.EMPTY);
            var body=new LinkedHashMap<Pos,Cell>();
            for(Cell c:nested.cells.values()) {
                body.put(c.pos(),c);
                var original=nested.assembly.poses.get(new Address(c.part(),c.pos()));
                if(original!=null)bases.put(c.pos(),original);
            }
            // The parent may have extended or patched a named, already placed structure.
            var inverse=piece.transform.inverse();
            for(Cell c:overrides) {
                Pos local=inverse.at(c.pos());
                Cell prior=body.get(local);
                var projected=assembly.poses.get(new Address(c.part(),c.pos()));
                if(prior!=null && prior.block().equals(c.block()) &&
                        rotatedSources(prior.sources(),piece.transform).equals(c.sources()))continue;
                var localState=Assembly.orient(profile,c,inverse,projected,piece.placement.span());
                if(localState.placement()==null)bases.remove(local);
                else bases.put(local,localState.placement());
                body.put(local,new Cell(Blueprint.MAIN,local,c.block(),localState.current(),c.owner(),rotatedSources(c.sources(),inverse)));
                if(!bound.contains(local))bound=bound.union(Region.box(local,local));
            }
            boolean entityOnly=bound.isEmpty();
            if(entityOnly)bound=nested.occupied.get(sourcePart);
            Region run=nested.running.getOrDefault(sourcePart,Region.EMPTY).union(bound);
            for(Cell cell:body.values())run=run.union(SpatialRules.motionEnvelope(cell));
            var item=new Blueprint.Part(Blueprint.MAIN,dimensions.getOrDefault(piece.part,"minecraft:overworld"),
                    options.pin,bound.min(),bound.max(),run.min(),run.max());
            // A parent may have filled slots on a holder after fixed placement. Recover the
            // updated holder in fragment coordinates before the solver projects it again.
            var tiles=options.deferred?nested.blockEntities:
                    Assembly.attachments(blockEntities,nested.path,piece.part).stream()
                            .map(tile->SpatialRules.transformBlockEntity(tile,inverse)).toList();
            return new Blueprint(Json.id("piece"),design,profile.id(),name,List.of(item),
                    List.copyOf(body.values()),List.copyOf(nested.ports.values()),nested.entities,tiles,
                    Json.obj("entityOnly",entityOnly,"fixedBounds",Assembly.fixedBounds(nested,sourcePart)));
        }

        void arrange() {
            if(pieces.isEmpty())throw error(decl,"LAYOUT","缺少可放置实例");
            var active=new LinkedHashSet<String>();
            for(var entry:arrangements.entrySet())if(entry.getValue().deferred)active.add(pieces.get(entry.getKey()).part);
            for(var link:connect)active.add(internal.get(ref(link.from())).part());
            for(String id:active)arrangePart(id,active.size()>1);
            expose.values().removeIf(e->active.contains(internal.get(e.source).part()));
        }

        void arrangePart(String id,boolean separateParts) {
            var solver = new Layout(decl.name(),path.isEmpty() && layoutDesign!=null?layoutDesign:design,profile.id()).profile(profile);
            var fragments=new LinkedHashMap<String,Blueprint>();
            var bases=new LinkedHashMap<String,Map<Pos,Assembly.Placement>>();
            var installed=installedPose.apply(id);
            solver.assembledStates(!path.isEmpty(),(instance,cell,pose)->{
                var piece=pieces.get(instance);
                var original=bases.get(instance).get(cell.pos());
                var state=Assembly.orient(profile,cell,pose,original,piece.placement.span());
                if(path.isEmpty() || installed!=null && choosesAxes(piece)) {
                    var target=path.isEmpty() || Assembly.upright(installed)?state:
                            Assembly.orient(profile,cell,installed.compose(pose),original,piece.placement.span());
                    var placed=target.placement();
                    if(placed!=null && placed.pending()!=null && !placed.unknown())
                        throw new IllegalArgumentException(placed.pending());
                }
                return state.current();
            });
            var edits=new LinkedHashMap<String,List<Cell>>();
            var fixed=new ArrayList<Cell>();
            for(var entry:cells.entrySet()) {
                Cell cell=entry.getValue();
                if(!id.equals(cell.part()))continue;
                String key=inheritedCells.get(entry.getKey());
                if(key==null&&!cell.owner().equals(path)) {
                    for(var p:pieces.entrySet()) {
                        String owner=p.getValue().frame.path;
                        if(id.equals(p.getValue().part)&&(cell.owner().equals(owner)||cell.owner().startsWith(owner+"."))) {
                            key=p.getKey();break;
                        }
                    }
                }
                if(key!=null)edits.computeIfAbsent(key,k->new ArrayList<>()).add(cell);
                else fixed.add(new Cell(Blueprint.MAIN,cell.pos(),cell.block(),cell.state(),cell.owner(),cell.sources()));
            }
            // A projected part is represented by its merged edits rather than its original
            // child grid. Keep the displaced side available for the agreement checks too.
            for(var overlap:assembly.overlaps) {
                var placed=overlap.proposed().cell();
                var piece=pieces.get(overlap.alias());
                if(id.equals(placed.part()) && piece!=null && piece.placement.mode().equals("parts"))
                    edits.computeIfAbsent(overlap.alias(),k->new ArrayList<>()).add(placed);
            }
            if(path.isEmpty() && metadata.has("supportFaces")) {
                for(var item:metadata.getAsJsonArray("supportFaces")) {
                    var support=Json.GSON.fromJson(item,SpatialRules.ExternalSupport.class);
                    if(id.equals(support.part()))solver.externalSupport(support.pos(),support.outside());
                }
            }
            for(var entry:pieces.entrySet()) {
                String name=entry.getKey(); Piece piece=entry.getValue();
                var local=new LinkedHashMap<Pos,Assembly.Placement>();
                bases.put(name,local);
                if(piece.placement.mode().equals("parts")) {
                    if(piece.mapping.values().stream().noneMatch(p->p.destination.equals(id)))continue;
                    var fixedSlice=Assembly.projected(this,piece,name,id,edits.getOrDefault(name,List.of()),design,profile.id());
                    for(var cell:fixedSlice.cells()) {
                        var placement=assembly.poses.get(new Address(id,cell.pos()));
                        if(placement!=null)local.put(cell.pos(),placement);
                    }
                    fragments.put(name,fixedSlice);
                    solver.fixed(name,fixedSlice,Pos.ZERO);
                    solver.orientation(name,Transform.IDENTITY);
                    continue;
                }
                if(!piece.part.equals(id))continue;
                Arrangement opt=arrangements.get(name);
                var frag=fragment(name,piece,opt,edits.getOrDefault(name,List.of()),local);
                fragments.put(name,frag);
                Pos at=piece.transform.at(opt.pin);
                switch(piece.placement.mode()) {
                    case "fixed" -> {
                        if(opt.relative!=null||opt.dockFixed!=null&&piece.placement.at()==null)solver.auto(name,frag);
                        else solver.fixed(name,frag,at);
                    }
                    case "auto" -> solver.auto(name,frag);
                    case "flexible" -> {
                        if(opt.within==null)throw error(piece.placement,"ANCHOR","flexible 需要 within 指定锚点范围");
                        if(opt.within.isEmpty())throw error(piece.placement,"NO_SOLUTION",name+" empty anchor region");
                        solver.flexible(name,frag,at,opt.within);
                    }
                }
                solver.orientation(name,piece.transform);
                if(piece.placement.mode().equals("auto") && Collections.disjoint(piece.placement.options().keySet(),
                        Set.of("up","forward","rotate","mirror")))solver.anyOrientation(name);
                if(opt.relative!=null)solver.relative(name,opt.relative,opt.offset);
                if(opt.inside!=null) {
                    if(opt.inside.isEmpty())throw error(piece.placement,"NO_SOLUTION",name+" empty placement region");
                    solver.inside(name,opt.inside);
                }
                if(opt.turns!=null)solver.rotations(name,opt.turns);
            }
            var claims=new SharedLayout(this,profile,id,fragments,fixed,bases);
            if(Semantics.isV3())claims.offsets(records("obligations"));
            solver.cellClaims(claims);
            solver.fixedCells(fixed.stream().filter(c->!claims.omitted("",c.pos())).toList());
            solver.fixedContents(Assembly.attachments(entities,path,id,false),Assembly.attachments(blockEntities,path,id,false));
            var section=assembly.local(id);
            if(section.size!=null) {
                var area=Region.fixed(section.size,section.origin);
                solver.bounds(area.min(),area.max());
            }
            var byReceiver=new HashMap<String,Layout.Timing>();
            for(var edge:edges)if(edge.has("protocol") && edge.getAsJsonObject("protocol").has("earliestGt")) {
                String to=edge.get("to").getAsString();
                var timing=edge.getAsJsonObject("protocol");
                TransportContracts.resolveReceiver(this,edge,timing);
                if(timing.has("declaredMinimumPower")) {
                    if(edge.has("network"))networks.get(edge.get("network").getAsInt()).add("protocol",timing);
                    for(var entry:records("obligations")) {
                        var rule=entry.getAsJsonObject();
                        if(rule.has("destinationPath") && rule.get("destinationPath").getAsString().equals(child(path,to))
                                && rule.get("operation").getAsString().equals("connection"))rule.add("protocol",timing);
                    }
                }
                byReceiver.put(to,Json.GSON.fromJson(timing,Layout.Timing.class));
            }
            for(var c:connect) {
                String from=ref(c.from()),to=ref(c.to());
                if(!internal.get(from).part().equals(id))continue;
                var contract=byReceiver.getOrDefault(to,Layout.Timing.OPEN);
                if(c.using()==null)solver.connect(from,to,source(c,path,"connect"),contract);
                else solver.connectUsing(from,to,source(c,path,"connect"),connectorName(c),contract);
            }
            for(var entry:pieces.entrySet())if(entry.getValue().part.equals(id)) {
                String name=entry.getKey();
                Arrangement opt=arrangements.get(name);
                if(opt!=null && opt.dockFixed!=null)dock(solver,name,opt,entry.getValue().placement);
            }
            for(var entry:expose.entrySet()) {
                var e=entry.getValue();
                String key=e.source;
                var p=internal.get(key);
                if(p==null)throw error(e.declaration,"UNKNOWN_OR_PRIVATE",key);
                if(p.part().equals(id))solver.expose(key,entry.getKey());
            }
            for(var latency:latencies)if(latency.part.equals(id))
                solver.requireLatency(latency.source,latency.destination,latency.limitGt);
            // A priority and the following weighted/Pareto block are separate comparisons.
            // Their relative declaration order survives a save/resume of the logic stage.
            boolean outerPreference=false;
            if(metadata.has("preferences"))for(var item:metadata.getAsJsonArray("preferences")) {
                var group=item.getAsJsonObject();
                if(!group.has("terms"))continue;
                String owner=group.get("path").getAsString();
                if(path.equals(owner) && id.equals(group.get("part").getAsString()))solver.preference(group);
                else if(!path.isEmpty() && (owner.isEmpty() || path.startsWith(owner+".")))outerPreference=true;
            }
            solver.assemblyScope(!path.isEmpty() || separateParts,outerPreference);
            var partition=assembly.partitions.get(id);
            IncrementalLayout.configure(solver,path,id,partition==null?anchor:partition.anchor);
            solver.hardMetrics(path,id,metadata.getAsJsonArray("obligations"));
            var result=LayoutFrontier.solve(path,id,solver,budget);
            if(result.status()==Layout.Status.BUDGET_EXHAUSTED && !LayoutFrontier.retaining(result)
                    || result.status()==Layout.Status.CANCELLED)
                throw new WorkBudget.Stop(result.detail(),result.status()==Layout.Status.CANCELLED);
            if(result.blueprint()==null)throw error(decl,result.status().toString(),result.detail());
            Blueprint bp=result.blueprint();
            claims.begin(fixed);
            cells.keySet().removeIf(key->key.part.equals(id));
            inheritedCells.keySet().removeIf(key->key.part.equals(id));
            assembly.poses.keySet().removeIf(key->key.part.equals(id));
            occupied.remove(id);
            running.remove(id);
            var layoutInfo=bp.metadata().getAsJsonObject("layout");
            var transforms=layoutInfo.getAsJsonObject("transforms");
            // The solver owns local piece names. The original fragment owns the absolute
            // instance and parameter paths, even when the whole machine is itself a child.
            var originals=new HashMap<Pos,Cell>();
            var retained=new LinkedHashMap<Address,Assembly.Placement>();
            for(var entry:fragments.entrySet()) {
                String name=entry.getKey();
                var pose=Json.GSON.fromJson(transforms.get(name),Transform.class);
                String owner=pieces.get(name).frame.path;
                for(var cell:entry.getValue().cells()) {
                    if(claims.skip(name,cell,pose,bases.get(name).get(cell.pos())))continue;
                    var position=pose.at(cell.pos());
                    Address destination=new Address(id,position);
                    inheritedCells.put(destination,name);
                    var state=Assembly.orient(profile,cell,pose,bases.get(name).get(cell.pos()),pieces.get(name).placement.span());
                    if(state.placement()!=null)retained.put(destination,state.placement());
                    if(cell.owner().equals(owner) || cell.owner().startsWith(owner+".")) originals.put(position,cell);
                }
            }
            var transformedOrigins=new HashSet<Source>();
            for(var cell:bp.cells()) {
                var before=originals.get(cell.pos());
                String owner=before==null?cell.owner():before.owner();
                if(cell.owner().startsWith("connect[")) {
                    requireSupported(cell,decl);
                    owner=child(path,cell.owner());
                }
                var sources=before==null?cell.sources():placedSources(cell,before,transformedOrigins);
                put(new Cell(id,cell.pos(),cell.block(),cell.state(),owner,sources),false,decl);
            }
            // A checked push connector deliberately puts its first load in the head's one-block stroke.
            // Carry the two actual owners and this exact contact through any outer transformations.
            for(var evidence:layoutInfo.getAsJsonObject("timing").entrySet()) {
                var route=evidence.getValue().getAsJsonObject();
                if(!route.has("implementation") || !"piston-push".equals(route.get("implementation").getAsString()))continue;
                String driver=route.get("driver").getAsString();
                var source=Json.GSON.fromJson(layoutInfo.getAsJsonObject("ports").get(driver),Blueprint.Port.class);
                var piston=cells.get(new Address(id,source.pos()));
                var first=cells.get(new Address(id,source.outside()));
                if(piston==null || first==null || !first.material())throw error(decl,"MOTION_CONFLICT","Missing payload at "+source.outside().key());
                var point=Region.box(source.outside(),source.outside());
                var load=point;
                if(Semantics.isV3()) {
                    var receiver=Json.GSON.fromJson(layoutInfo.getAsJsonObject("ports").get(evidence.getKey()),Blueprint.Port.class);
                    load=Region.box(source.outside(),receiver.pos());
                }
                assembly.motionSharing.add(new Assembly.Consent("pistonPayload",id,piston.owner(),first.owner(),
                        point,load,Transform.IDENTITY,Transform.IDENTITY,decl.span(),driver));
            }
            assembly.poses.putAll(retained);
            for(var port:bp.ports()) {
                var declaration=expose.get(port.name());
                String owner=declaration==null?child(path,port.owner()):internal.get(declaration.source).owner();
                var solved=new Blueprint.Port(port.name(),port.direction(),port.type(),id,port.pos(),port.face(),owner,
                        port.aggregate(),port.lane(),port.readonly());
                if(declaration!=null)publish(port.name(),declaration,solved);
                else addPort(solved,decl);
            }
            for(var list:List.of(entities,blockEntities))list.removeIf(obj->obj.get("part").getAsString().equals(id));
            for(var obj:bp.entities()) {obj.addProperty("part",id);entities.add(obj);}
            for(var obj:bp.blockEntities()) {obj.addProperty("part",id);blockEntities.add(obj);}
            for(var entry:pieces.entrySet()) {
                Piece original=entry.getValue();
                if(!fragments.containsKey(entry.getKey()))continue;
                boolean projected=original.placement.mode().equals("parts");
                Transform pose=Json.GSON.fromJson(transforms.get(entry.getKey()),Transform.class);
                var placed=projected?original:original.moved(pose);
                if(!projected && arrangements.get(entry.getKey()).deferred) {
                    assembly.inherit(original.frame.assembly,placed);
                    original.frame.probes.forEach((key,origin)->probes.putIfAbsent(
                            new Address(placed.destination(key.part),placed.pose(key.part).at(key.pos)),origin));
                }
                entry.setValue(placed);
                var solids=original.frame.entities.isEmpty()?original.frame.occupied:original.frame.structural;
                occupy(id,Assembly.project(placed,id,solids));
                var motion=Assembly.project(placed,id,original.frame.running);
                if(!motion.isEmpty())running.merge(id,motion,Region::union);
                if(projected)continue;
                projectPorts(entry.getKey(),placed,orientations.get(entry.getKey()).readonly);
                for(var record:placements)if(record.has("instance") && record.get("instance").getAsString().equals(original.frame.path)
                        && record.get("part").getAsString().equals(id))
                    record.add("transform",Json.GSON.toJsonTree(pose));
                Transform delta=pose.compose(original.transform.inverse());
                ports.replaceAll((label,port)->{
                    if(!id.equals(port.part())||!original.frame.path.equals(port.owner()))return port;
                    // Exposed ports already use the solved pose.
                    if(layoutInfo.getAsJsonObject("exposed").has(label))return port;
                    return new Blueprint.Port(label,port.direction(),port.type(),id,delta.at(port.pos()),delta.direction(port.face()),port.owner(),
                            port.aggregate(),port.lane(),port.readonly());
                });
            }
            if(id.equals(Blueprint.MAIN))metadata.add("layout",layoutInfo);
            else {
                if(!metadata.has("partLayouts"))metadata.add("partLayouts",new JsonObject());
                metadata.getAsJsonObject("partLayouts").add(id,layoutInfo);
            }
            placements.add(Json.obj("solver",bp.metadata(),"part",id,"work",result.work()));
        }

        private Map<String,Source> placedSources(Cell solved,Cell original,Set<Source> transformedOrigins) {
            var traced=new LinkedHashMap<String,Source>();
            new TreeMap<>(solved.sources()).forEach((field,s)->{
                // Rotating e.g. a wire can rename a side property. Match its lexical origin.
                Source old=original.sources().get(field);
                if(old==null || old.start()!=s.start() || !old.file().equals(s.file()))
                    old=new TreeMap<>(original.sources()).values().stream().filter(prior->prior.file().equals(s.file()) &&
                            prior.start()==s.start() && prior.end()==s.end() && prior.reason().equals(s.reason())).findFirst().orElse(s);
                var moved=old.path().equals(s.path())?s:new Source(s.file(),s.line(),s.column(),s.start(),s.end(),
                        old.path(),s.reason(),s.chain());
                if(!moved.equals(old) && transformedOrigins.add(moved))recordOrigin(moved,old,List.of(old));
                traced.put(field,moved);
            });
            return traced;
        }

        void dock(Layout solver,String name,Arrangement opt,Place placement) {
            String fixed=opt.dockFixed;
            var fixedPort=internal.get(fixed);
            if(fixedPort==null)throw error(placement,"DOCK","找不到对接端口 "+fixed);
            String prefix=name+".";
            var explicit=new LinkedHashSet<String>();
            for(var link:connect) {
                String from=ref(link.from()),to=ref(link.to());
                if(from.equals(fixed)&&to.startsWith(prefix))explicit.add(to);
                if(to.equals(fixed)&&from.startsWith(prefix))explicit.add(from);
            }
            String moving;
            if(opt.dockLocal!=null)moving=opt.dockLocal.startsWith(prefix)?opt.dockLocal:prefix+opt.dockLocal;
            else if(explicit.size()==1)moving=explicit.iterator().next();
            else {
                var choices=internal.entrySet().stream().filter(e->e.getKey().startsWith(prefix))
                        .filter(e->e.getValue().type().equals(fixedPort.type())&&e.getValue().part().equals(fixedPort.part()))
                        .filter(e->!e.getValue().direction().equals(fixedPort.direction())||fixedPort.direction().equals("inout")).toList();
                if(choices.size()!=1)throw error(placement,"DOCK","请以 dock ("+fixed+", 本地端口) 指定唯一端口");
                moving=choices.getFirst().getKey();
            }
            var movingPort=internal.get(moving);
            if(movingPort==null||!movingPort.part().equals(fixedPort.part()))throw error(placement,"DOCK","对接端口不在同一分区 "+moving);
            boolean reverse=fixedPort.direction().equals("input")||movingPort.direction().equals("output");
            Expr dock=placement.options().get("dock");
            boolean indexed=dock instanceof Index || dock instanceof Tuple pair && pair.items().stream().anyMatch(Index.class::isInstance);
            PortContracts.check(reverse?movingPort:fixedPort,reverse?fixedPort:movingPort,indexed);
            solver.align(fixed,moving);
        }

        JsonObject regionBounds(Region region,Transform pose) {
            var target=region.transform(pose);
            return Json.obj("min",target.min(),"max",target.max(),"cells",target);
        }
        void completeMetadata(AssemblyIndex index) {
            new ExpansionEvidence(Expansion.this,this,index).complete();
        }
        List<Blueprint.Part> finishLayout() {
            if(occupied.isEmpty())throw error(decl,"NO_PHYSICAL_SIZE","没有实际放置内容");
            var index=new AssemblyIndex(this);
            InstallationRequirements.verify(records("obligations"),index,profile);
            var parts=new ArrayList<Blueprint.Part>();
            for(var e:occupied.entrySet()) {
                String key=e.getKey();
                Region box=e.getValue(), run=running.getOrDefault(key,Region.EMPTY).union(box);
                var spec=assembly.partitions.get(key);
                var dimension=spec!=null && spec.dimension!=null?spec.dimension:dimensions.getOrDefault(key,"minecraft:overworld");
                parts.add(new Blueprint.Part(key,dimension,spec==null?anchor:spec.anchor,box.min(),box.max(),run.min(),run.max()));
            }
            SpaceUsage.capture(this,profile,metadata);
            assembly.pending(this,metadata);
            index.geometry(Expansion.this,parts);
            metadata.add("anchors",Json.GSON.toJsonTree(anchors));
            metadata.add("instancePlacements",Json.GSON.toJsonTree(placements));
            metadata.add("connections",Json.GSON.toJsonTree(links));
            completeMetadata(index);
            metadata.add("unchecked",Json.GSON.toJsonTree(unchecked));
            metadata.add("entry",Json.GSON.toJsonTree(definitions.name(decl)));
            networks.addAll(ports.values().stream().map(v->Json.obj("port",v)).toList());
            return parts;
        }
    }
}
