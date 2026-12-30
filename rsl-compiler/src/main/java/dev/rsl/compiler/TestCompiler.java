package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Scenario.*;
import dev.rsl.lang.*;
import dev.rsl.lang.Ast.*;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.WorkBudget;
import dev.rsl.space.Region;
import dev.rsl.space.SpatialRules;
import dev.rsl.space.Transform;
import java.util.*;

import static dev.rsl.compiler.Sources.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.lang.Values.*;

/** Lower test programs independently. A frozen test never evaluates a function in an edited source tree. */
final class TestCompiler {
    private final Sources defs;
    private final Set<String> editable;
    private final JsonObject sceneParameters=new JsonObject();
    private final JsonObject sceneOrigins=new JsonObject();
    private final JsonArray layers=new JsonArray();

    private JsonArray sceneTypes=new JsonArray();
    JsonArray sceneTypes() { return sceneTypes; }
    JsonObject sceneParameters() { return sceneParameters; }
    JsonObject sceneOrigins() { return sceneOrigins; }
    private final Blueprint machine;
    private Map<String,Blueprint.Port> logicPorts;
    private final JsonArray pendingTeardown=new JsonArray();
    JsonArray pendingTeardown() { return pendingTeardown; }
    private final Map<Integer,Map<Integer,Integer>> waitGroupEnds=new LinkedHashMap<>();
    Map<Integer,Map<Integer,Integer>> waitGroupEnds() { return waitGroupEnds; }
    private final Deque<String> iterations=new ArrayDeque<>();
    private final TargetProfile profile;
    private final JsonObject deps = new JsonObject();
    private final JsonObject conditions = new JsonObject();
    private final Map<String,Pos> mounts = new LinkedHashMap<>();
    private final List<Trial> trials = new ArrayList<>();
    private final List<Action> actions = new ArrayList<>();
    private final List<Check> checks = new ArrayList<>();
    private final JsonObject policies = new JsonObject();
    private final List<Integer> stateWaits = new ArrayList<>();
    private JsonArray script;
    private boolean feedbackClosed;
    private final Map<String,Object> vars = new LinkedHashMap<>();
    private final Map<String,JsonObject> observations = new LinkedHashMap<>();
    private final Set<Cell> probes = new LinkedHashSet<>();
    private final Map<String,Set<JsonObject>> fixedTargets = new HashMap<>();
    private Map<Cell,Set<Integer>> holderSlots;
    private Decl bench;
    private Eval eval;
    private final Map<String,String> variables=new HashMap<>();
    private JsonObject guard;
    private int nextSlot;
    private int t;
    private String phase;

    TestCompiler(Sources defs, Blueprint machine, String lock,TargetProfile profile,Set<String> editable) {
        this.defs=defs;
        this.machine=machine;
        this.profile=profile;
        this.editable=editable;
        Semantics.stamp(deps);
        deps.addProperty("dependencies",lock);
        deps.addProperty("profileId",profile.id());
        deps.addProperty("minecraft",profile.minecraft());
        deps.addProperty("loader",profile.loader());
    }
    private Eval interpreter(Decl d) { return new Eval(defs.visible(d),d.span().file(),defs::visible); }

    void prepareScene(EntryBinding binding) {
        var d=binding.target();
        var bound=environment(d,binding.arguments(),interpreter(binding.caller()),binding.scope(),
                new LinkedHashSet<>(),binding.types(),binding.caller()==d?d:binding.caller().target());
        binding.confirm(defs,bound);
        binding.origins().forEach((k,v)->sceneOrigins.add(k,Json.GSON.toJsonTree(v)));
    }

    String dimension(Decl scene) {
        String dimension="minecraft:overworld";
        var world=conditions.getAsJsonObject("world");
        if(world!=null && world.get("kind").getAsString().equals("empty") && !world.getAsJsonArray("args").isEmpty())
            dimension=world.getAsJsonArray("args").get(0).getAsString();
        if(conditions.has("dimension"))dimension=conditions.get("dimension").getAsString();
        dimension=switch(dimension) {
            case "minecraft:nether" -> "minecraft:the_nether";
            case "minecraft:end" -> "minecraft:the_end";
            default -> dimension;
        };
        if(!profile.dimensions().contains(dimension))throw error(scene,"DIMENSION",dimension);
        return dimension;
    }

    List<Trial> logicTrials(Decl test,EntryBinding binding,Map<String,Blueprint.Port> ports) {
        logicPorts=ports;
        bindTest(test,binding);
        expandTrials(test,binding);
        return List.copyOf(trials);
    }

    private Decl bindTest(Decl test,EntryBinding binding) {
        if(!test.kind().equals("testbench"))throw error(test,"TEST",test.name());
        bench=test;
        eval=interpreter(test);
        vars.putAll(binding.testValues());
        deps.add("testParameters",EntryBinding.values(vars,test.params(),null));
        deps.add("testOrigins",Json.GSON.toJsonTree(binding.testOrigins()));
        deps.add("testParameterDeclarations",EntryBinding.declarations(test));
        Decl design=defs.resolve(test,key(test.target()),test.target());
        if (machine!=null && (machine.metadata().has("entry") ?
                !machine.metadata().get("entry").getAsString().equals(defs.name(design)) : !machine.name().equals(design.name())))
            throw error(test.target(),"WRONG_TARGET",machine.name());
        if (machine==null && logicPorts==null && !design.kind().equals("environment")) throw error(test,"TARGET",design.name());
        if (design.kind().equals("environment") && test.environment()!=null)
            throw error(test.environment(),"ENVIRONMENT","单测环境时不再指定第二个环境");
        Expr env=test.environment();
        if (env==null && !design.kind().equals("environment"))
            throw error(test.target(),"ENVIRONMENT","测试机器或元件需用 in 指定环境");
        Decl envDecl=env==null?design:defs.resolve(test,key(env),env);
        if (env==null) prepareScene(binding);
        else environment(envDecl,env instanceof Call c?c.args():List.of(),eval,vars,new LinkedHashSet<>(),
                EntryBinding.generics(env),env);
        if(conditions.has("logicWorld")) {
            var mode=conditions.get("logicWorld").getAsString();
            var world=conditions.getAsJsonObject("world");
            String kind=world==null?"":world.get("kind").getAsString();
            if(!Semantics.isV4() || !(mode.equals("save") && kind.equals("empty")
                    || mode.equals("reopen") && kind.equals("copy")))
                throw error(envDecl,"LOGIC_WORLD","logicWorld 需要 save + empty 或 reopen + copy");
            if(logicPorts!=null)
                throw error(envDecl,"LOGIC_UNSUPPORTED","保存与重开需要原版世界");
            if(machine==null || !machine.metadata().has("logic") ||
                    !machine.metadata().getAsJsonObject("logic").has("clock"))
                throw error(envDecl,"LOGIC_WORLD","保存与重开需要有时钟的逻辑工程");
        }
        for(var e:conditions.entrySet())if(e.getKey().startsWith("player.")) {
            var player=e.getValue().getAsJsonObject();
            if(!player.has("pos") || !player.has("mode"))throw error(envDecl,"PLAYER_BINDING",
                    e.getKey()+" 合并后仍缺 "+(!player.has("pos")?"at 位置":"mode 模式"));
        }
        return envDecl;
    }

    Scenario compile(Decl test,EntryBinding binding) {
        var envDecl=bindTest(test,binding);
        var design=binding.target();
        deps.add("environmentParameters",sceneParameters);
        deps.add("environmentOrigins",sceneOrigins);
        deps.add("environmentLayers",layers);
        deps.add("environmentParameterDeclarations",EntryBinding.declarations(envDecl));
        deps.add("environmentTypeArguments",sceneTypes);
        var required=new TreeSet<String>();
        for(var d:defs.dependencies(test,Set.of("fn","type","record","enum","environment","const")).values())
            if(!d.kind().equals("testbench")) {
                required.add(defs.name(d));
                deps.addProperty(defs.name(d),defs.text(d));
            }
        deps.addProperty(defs.name(test),defs.text(test));
        required.add(defs.name(test));
        required.add(defs.name(envDecl));
        deps.add("requiredDefinitions",Json.GSON.toJsonTree(required));
        if(design.kind().equals("environment")) {
            conditions.addProperty("environmentOnly",true);
            deps.add("fixedParameters",sceneParameters.deepCopy());
            deps.add("fixedTypeArguments",sceneTypes.deepCopy());
            mounts.putIfAbsent(Blueprint.MAIN,new Pos(0,80,0));
        } else if(machine!=null) {
            var fixed=new JsonObject();
            var effective=machine.metadata().getAsJsonObject("parameters");
            if (effective!=null) for (var p:design.params()) {
                String k=p.name();
                if (binding.editable(defs,editable,k)) continue;
                if (effective.has(k)) fixed.add(k,effective.get(k).deepCopy());
            }
            deps.add("fixedParameters",fixed);
            if (machine.metadata().has("typeArguments"))
                deps.add("fixedTypeArguments",machine.metadata().get("typeArguments").deepCopy());
            deps.add("portTypes",Json.GSON.toJsonTree(machine.ports().stream().map(Scenario::describe).toList()));
            deps.add("interface",Json.GSON.toJsonTree(machine.ports().stream().map(p->p.name()+"/"+p.type()+"/"+p.direction()).toList()));
            if (machine.parts().size()==1 && mounts.containsKey(Blueprint.MAIN))
                mounts.put(machine.parts().getFirst().id(),mounts.remove(Blueprint.MAIN));
            for(var key:mounts.keySet())if(machine.parts().stream().noneMatch(p->p.id().equals(key)))
                throw error(envDecl,"MOUNT","未知挂载分区 "+key);
            var actualDimensions=new JsonObject();
            var bindings=machine.metadata().getAsJsonObject("partBindings");
            for(var part:machine.parts()) {
                if(machine.parts().size()>1 && !mounts.containsKey(part.id()))
                    throw error(envDecl,"MOUNT","多分区机器须逐项指定 mount["+part.id()+"]");
                mounts.putIfAbsent(part.id(),new Pos(0,80,0));
                var partBinding=bindings==null?null:bindings.getAsJsonObject(part.id());
                boolean bound=partBinding==null || !partBinding.has("dimensionBound") || partBinding.get("dimensionBound").getAsBoolean();
                String chosen=bound?part.dimension():dimension(envDecl);
                if(partBinding!=null && partBinding.has("allowedDimensions")) {
                    var allowed=partBinding.getAsJsonArray("allowedDimensions");
                    if(!allowed.isEmpty() && !allowed.contains(new JsonPrimitive(chosen)))
                        throw error(envDecl,"DIMENSION",chosen+" 与分区 "+part.id()+" 的允许维度 "+allowed+" 冲突");
                }
                actualDimensions.addProperty(part.id(),chosen);
            }
            conditions.add("dimensions",actualDimensions);
        }
        expandTrials(test,binding);
        if(!probes.isEmpty())conditions.add("probes",Json.GSON.toJsonTree(probes));
        var playerOrder=Scenario.playerKeys(conditions);
        if(!playerOrder.isEmpty())conditions.add("playerOrder",Json.GSON.toJsonTree(playerOrder));
        deps.add("inputPolicy",obj("version",InputPolicy.VERSION,"timebase","T0","unit","gt",
                "sampling","pre,actions,post,tick","waitPhase","post","resume","nextOpenAction","trials",policies));
        var frozen=new Scenario(null,defs.name(test),defs.name(design),defs.name(envDecl),mounts,conditions,trials,deps).freeze(machine);
        return LogicObservationPlan.freeze(frozen,machine);
    }

    private void expandTrials(Decl test,EntryBinding binding) {
        eval=eval.projections((expr,scope)->worldQuery(expr)
                ?worldPosition(((Call)expr).args().getFirst().value(),scope):null);
        List<Cases> suites=test.body().stream().filter(Cases.class::isInstance).map(Cases.class::cast).toList();
        if(suites.isEmpty())run("default",test.body());
        else for(var suite:suites) {
            vars.clear(); vars.putAll(binding.testValues());
            Object all=value(suite.rows());
            if(!(all instanceof Iterable<?> rows))throw error(suite,"CASES","需要有限集合");
            for(var row:rows) {
                List<?> tuple=row instanceof List<?> list?list:List.of(row);
                if(tuple.size()!=suite.names().size())throw error(suite,"CASE_ARITY",tuple.toString());
                vars.clear(); vars.putAll(binding.testValues());
                for(int i=0;i<tuple.size();i++)vars.put(suite.names().get(i),tuple.get(i));
                var statements=new ArrayList<Stmt>(test.body().stream().filter(s->!(s instanceof Cases)).toList());
                statements.addAll(suite.body());
                run("case-"+(trials.size()+1),statements);
            }
        }
        if(trials.isEmpty()) throw error(test,"EMPTY_CASES","用例为空");
    }

    private Map<String,Object> environment(Decl d,List<Arg> params,Eval caller,Map<String,Object> vars,
                                           Set<String> active,List<String> types,Node site) {
        if(!d.kind().equals("environment") || !active.add(defs.name(d)))throw error(site,"ENVIRONMENT",active+" -> "+defs.name(d));
        var origins=new LinkedHashMap<String,Span>();
        var local=caller.bind(d,params,vars,types,site.span(),origins);
        if(active.size()==1) {
            sceneTypes=EntryBinding.typeValues(d,local);
            EntryBinding.values(local,d.params(),null).entrySet().forEach(e->sceneParameters.add(e.getKey(),e.getValue()));
            for(var p:d.params()) {
                var origin=origins.get(p.name());
                String reason=p.defaultValue()!=null&&origin.equals(p.defaultValue().span())?"default":"argument";
                sceneOrigins.add(p.name(),Json.GSON.toJsonTree(new Blueprint.Source(origin.file(),origin.line(),origin.column(),
                        origin.start(),origin.end(),p.name(),reason,List.of(defs.name(d),p.name()))));
            }
        }
        var interpreter=interpreter(d);
        deps.addProperty(defs.name(d),defs.text(d));
        var worlds=new LinkedHashMap<JsonElement,Node>();
        var importLocals=new LinkedHashMap<>(local);
        for (var s:d.body())if(s instanceof Binding b) {
            importLocals.put(b.name(),interpreter.binding(b,importLocals));
        } else if(s instanceof Command cmd && cmd.kind().equals("use")) {
            var use=cmd.args().getFirst();
            var paramsUsed=use instanceof Call c?c.args():List.<Arg>of();
            int begin=layers.size();
            environment(defs.resolve(d,key(use),use),paramsUsed,interpreter,importLocals,active,EntryBinding.generics(use),use);
            for (int i=begin;i<layers.size();i++)
                if(layers.get(i).getAsJsonObject().get("key").getAsString().equals("world"))
                    worlds.put(conditions.get("world"),use);
        }
        boolean selected=false;
        for(var s:d.body()) {
            if (s instanceof Command cmd && cmd.kind().equals("use")) continue;
            if(logicPorts!=null && !(s instanceof Binding || s instanceof Assign))
                throw error(s,"LOGIC_UNSUPPORTED","环境动作需要原版执行");
            if(s instanceof Assign a) {
                if(a.target() instanceof Index i && key(i.target()).equals("mount")) {
                    var index=i.indices().getFirst();
                    String part=index instanceof Name?key(index):String.valueOf(interpreter.eval(index,local));
                    mount(part,Eval.pos(interpreter.eval(a.value(),local)),a,d);
                } else {
                    String name=key(a.target());
                    switch(name) {
                        case "mount" -> mount(Blueprint.MAIN,Eval.pos(interpreter.eval(a.value(),local)),a,d);
                        case "world" -> {
                            if(!(a.value() instanceof Call c)) throw error(a,"WORLD","需要 empty/copy/seed");
                            selected=true;
                            setting("world",obj("kind",key(c),"args",c.args().stream().map(arg->interpreter.eval(arg.value(),local)).toList()),a,d);
                        }
                        case "chunks" -> setting(name,new JsonPrimitive(key(a.value())),a,d);
                        default -> setting(name,Json.GSON.toJsonTree(interpreter.eval(a.value(),local)),a,d);
                    }
                }
            } else if(s instanceof Command cmd && cmd.kind().equals("player")) {
                if(cmd.args().size()==1 && cmd.args().getFirst() instanceof Call partial)
                    player(d,partial,cmd,null,interpreter,local);
                else player(d,cmd.name(),cmd,cmd.args().getFirst(),cmd.args().getLast(),null,interpreter,local);
            } else if(s instanceof Block b && b.kind().equals("player")) {
                player(d,(Call)b.subject(),b,b.body(),interpreter,local);
            } else if(s instanceof Command cmd && cmd.kind().equals("expr") && cmd.args().getFirst() instanceof Call call
                    && key(call).equals("assumeSite")) {
                String id=(String)interpreter.eval(arguments(call,"id").get("id"),local);
                if(!id.startsWith("unknown-"))throw error(call,"SITE_REFERENCE","请引用 site.json 的 unknown[].id");
                if(!conditions.has("assumptions"))conditions.add("assumptions",new JsonArray());
                var reference=new JsonPrimitive(id);
                var selectedIds=conditions.getAsJsonArray("assumptions");
                if(!selectedIds.contains(reference))selectedIds.add(reference);
                log("assumeSite",null,reference,cmd,d);
            } else if(s instanceof Command cmd && cmd.kind().equals("expr") && cmd.args().getFirst() instanceof Call call
                    && key(call).equals("overlay")) {
                var args=arguments(call,"region","block","dimension");
                var block=interpreter.eval(args.get("block"),local);
                var layer=obj("region",interpreter.eval(args.get("region"),local),
                        "block",block instanceof Eval.Struct value?value.fields().get("id"):block);
                if(block instanceof Eval.Struct value) {
                    for(String field:List.of("state","nbt"))if(value.fields().containsKey(field))
                        layer.add(field,Json.GSON.toJsonTree(value.fields().get(field)));
                }
                if(args.containsKey("dimension"))layer.addProperty("dimension",dimensionName(interpreter.eval(args.get("dimension"),local)));
                if(!conditions.has("overlays"))conditions.add("overlays",new JsonArray());
                conditions.getAsJsonArray("overlays").add(layer);
                log("overlay",null,layer,cmd,d);
            } else if (s instanceof Binding b) {
                local.put(b.name(),importLocals.get(b.name()));
            } else throw error(s,"ENVIRONMENT",defs.text(s));
        }
        if(!selected && worlds.size()>1)throw error(site,"WORLD_CONFLICT","多个世界底本 "+worlds.entrySet().stream()
                .map(e->e.getKey()+" @ "+e.getValue().span().location()).toList()+"，请在本层显式指定 world");
        active.remove(defs.name(d));
        return local;
    }

    private void setting(String key,JsonElement value,Node where,Decl owner) {
        log(key,conditions.get(key),value,where,owner);
        conditions.add(key,value);
    }
    private void mount(String part,Pos at,Node where,Decl owner) {
        log("mount["+part+"]",mounts.put(part,at),at,where,owner);
    }
    private void log(String key,Object old,Object replacement,Node where,Decl owner) {
        var step=obj("order",layers.size()+1,"owner",defs.name(owner),"key",key,"value",replacement,
                "source",source(where,defs.name(owner),"environment"));
        if(old!=null)step.add("previous",Json.GSON.toJsonTree(old));
        layers.add(step);
    }

    private static String dimensionName(Object value) {
        return switch(String.valueOf(value)) {
            case "minecraft:nether" -> "minecraft:the_nether";
            case "minecraft:end" -> "minecraft:the_end";
            default -> String.valueOf(value);
        };
    }
    private static Map<String,Expr> arguments(Call call,String... keys) {
        var result=new LinkedHashMap<String,Expr>();
        for(var item:call.args())result.put(item.name()==null?keys[result.size()]:item.name(),item.value());
        return result;
    }

    private void player(Decl owner,Call fields,Node site,List<Stmt> body,Eval interpreter,Map<String,Object> local) {
        Expr at=null,mode=null;
        for(var field:fields.args())if(field.name().equals("at"))at=field.value();else mode=field.value();
        player(owner,key(fields),site,at,mode,body,interpreter,local);
    }
    private void player(Decl owner,String name,Node site,Expr at,Expr mode,List<Stmt> body,
                        Eval interpreter,Map<String,Object> local) {
        String label="player."+name;
        var data=conditions.has(label)?conditions.getAsJsonObject(label).deepCopy():obj();
        if(at!=null)data.add("pos",Json.GSON.toJsonTree(interpreter.eval(at,local)));
        if(mode!=null)data.addProperty("mode",String.valueOf(interpreter.eval(mode,local)));
        if(body!=null) {
            var actions=new ArrayList<Action>();
            playerScript(owner,body,name,interpreter,new LinkedHashMap<>(local),0,actions);
            data.add("actions",Json.GSON.toJsonTree(actions));
        }
        setting(label,data,site,owner);
    }

    private int playerScript(Decl owner,List<Stmt> body,String player,Eval interpreter,
                             Map<String,Object> local,int gt,List<Action> steps) {
        for (var step:body) {
            switch (step) {
                case Wait w -> {
                    int wait=ticks(interpreter.eval(w.duration(),local));
                    if(wait<0)throw error(w,"NEGATIVE_DURATION",defs.text(w));
                    gt=Math.addExact(gt,wait);
                }
                case Binding binding -> local.put(binding.name(),interpreter.binding(binding,local));
                case For loop -> {
                    var values=interpreter.eval(loop.iterable(),local);
                    if(!(values instanceof Iterable<?> rows))throw error(loop,"PLAYER","需要有限动作序列");
                    for(var row:rows) {
                        var nested=new LinkedHashMap<>(local);
                        nested.put(loop.name(),row);
                        gt=playerScript(owner,loop.body(),player,interpreter,nested,gt,steps);
                    }
                }
                case If i -> gt=playerScript(owner,bool(interpreter.eval(i.condition(),local))?i.thenBody():i.elseBody(),
                        player,interpreter,new LinkedHashMap<>(local),gt,steps);
                case Command cmd when cmd.kind().equals("expr") && cmd.args().getFirst() instanceof Call c ->
                    steps.add(request(c,gt,player,interpreter,local,source(c,defs.name(owner)+"."+player,"player")));
                default -> throw error(step,"PLAYER","无法执行玩家动作 "+defs.text(step));
            }
        }
        return gt;
    }

    private Action request(Call call,int gt,String player,Eval interpreter,Map<String,Object> local,Blueprint.Source src) {
        String fn=key(call);
        var data=obj();
        var args=switch(fn) {
            case "movePlayer" -> arguments(call,"at","dimension");
            case "setPlayerMode" -> arguments(call,"mode");
            case "setPlayerSlot" -> arguments(call,"slot","stack");
            case "useBlock" -> arguments(call,"at","face","slot");
            case "takeSlot" -> arguments(call,"at","slot","dimension");
            case "loadChunk","unloadChunk" -> arguments(call,"x","z","dimension");
            default -> throw error(call,"ACTION","无法执行试验动作 "+fn);
        };
        for(var entry:args.entrySet()) {
            String name=entry.getKey();
            Expr arg=entry.getValue();
            if(name.equals("stack")) {
                if(Semantics.isV3(Semantics.revision(deps))) {
                    if(!(interpreter.eval(arg,local) instanceof Eval.Struct stack) || !stack.type().equals("ItemStack"))
                        throw error(arg,"PLAYER","需要 ItemStack");
                    // Keep component names and values in the same shape used by initial inventories.
                    var item=Json.GSON.toJsonTree(stack.fields()).getAsJsonObject();
                    var components=item.getAsJsonObject("components");
                    SpatialRules.validateInventory(profile,item.get("id").getAsString(),item.get("count").getAsInt(),components);
                    if(components.isEmpty())item.remove("components");
                    item.addProperty("slot",integer(interpreter.eval(args.get("slot"),local)));
                    data.add("inventory",Json.GSON.toJsonTree(List.of(item)));
                    continue;
                }
                if(!(arg instanceof Call payload) || !key(payload).equals("stack"))
                    throw error(arg,"PLAYER","需要 stack(item,count)");
                var supplied=payload.args();
                var item=obj("id",interpreter.eval(supplied.getFirst().value(),local),"count",1,
                        "slot",integer(interpreter.eval(args.get("slot"),local)));
                for(int i=1;i<supplied.size();i++) {
                    var a=supplied.get(i);
                    item.add(a.name()==null?"count":a.name(),Json.GSON.toJsonTree(interpreter.eval(a.value(),local)));
                }
                data.add("inventory",Json.GSON.toJsonTree(List.of(item)));
            } else {
                Object argValue=interpreter.eval(arg,local);
                switch(name) {
                    case "dimension" -> data.addProperty("dimension",dimensionName(argValue));
                    case "face" -> data.addProperty("face",switch(String.valueOf(argValue)) {
                        case "+X" -> "east"; case "-X" -> "west"; case "+Y" -> "up"; case "-Y" -> "down";
                        case "+Z" -> "south"; case "-Z" -> "north"; default -> throw error(arg,"FACE","需要面方向");
                    });
                    case "slot" -> { if(!fn.equals("setPlayerSlot"))data.addProperty("slot",integer(argValue)); }
                    case "x","z" -> data.addProperty(name,integer(argValue));
                    default -> data.add(name.equals("at")?"pos":name,Json.GSON.toJsonTree(argValue));
                }
            }
        }
        String kind=switch(fn) {
            case "movePlayer" -> "move";
            case "setPlayerMode" -> "mode";
            case "setPlayerSlot" -> "inventory";
            case "useBlock" -> "use";
            case "takeSlot" -> "take";
            default -> {
                data.addProperty("loaded",fn.equals("loadChunk"));
                yield "chunk";
            }
        };
        return new Action(gt,kind,player,data,src);
    }

    private void effect(Call call,Blueprint.Source source) {
        if(key(call).equals("uncovered")) {
            var args=arguments(call,"tag","minimum");
            String tag=textValue(args.get("tag"));
            var rule=obj();
            if(args.containsKey("minimum")) {
                int minimum=integer(value(args.get("minimum")));
                if(minimum<=0)throw error(args.get("minimum"),"COVERAGE_MINIMUM","最低触发次数须为正整数");
                rule.addProperty("minimum",minimum);
            }
            if(!conditions.has("coverage"))conditions.add("coverage",new JsonArray());
            if(!conditions.getAsJsonArray("coverage").contains(new JsonPrimitive(tag)))
                conditions.getAsJsonArray("coverage").add(tag);
            action(new Action(t,"uncovered",tag,rule,source),false);
            return;
        }
        openAction();
        action(request(call,t,"",eval,vars,source),true);
    }
    private Object value(Expr e) { return eval.eval(e,vars); }
    private JsonObject contact(Expr target,JsonObject query) {
        String label;
        if (target instanceof Index index && index.indices().size()==1) {
            label=portLabel(index.target());
            query.add("index",expression(index.indices().getFirst()));
        } else label=portLabel(target);
        channels(target,label);
        query.addProperty("port",label);
        return query;
    }
    private List<Blueprint.Port> channels(Expr target,String name) {
        if(logicPorts!=null) {
            // The expansion frame already contains the resolved public lanes, still without positions.
            var scalar=logicPorts.get(name);
            if(scalar!=null)return List.of(scalar);
            var lanes=new ArrayList<Blueprint.Port>();
            for(int i=0;;i++) {
                var pin=logicPorts.get(name+"["+i+"]");
                if(pin==null)break;
                lanes.add(pin);
            }
            if(lanes.isEmpty())throw error(target,"PORT",name);
            return lanes;
        }
        if (machine==null) throw error(target,"PORT",name);
        try { return Signals.channels(machine,name); }
        catch (IllegalArgumentException e) { throw error(target,"PORT",e.getMessage()); }
    }
    private String portLabel(Expr e) {
        if(e instanceof Member m && m.target() instanceof Name n && n.name().equals("dut"))return m.name();
        throw error(e,"PORT",defs.text(e));
    }
    private void run(String id,List<Stmt> body) {
        t=0;
        actions.clear(); checks.clear();
        stateWaits.clear();
        feedbackClosed=false;
        observations.clear();
        variables.clear();
        guard=null;
        nextSlot=0;
        phase="setup";
        var setup=script=new JsonArray();
        for(var s:body) if (s instanceof Block b && b.kind().equals("setup")) block(b.body(),null,null);
        int warm=t;
        actions.replaceAll(a->new Action(a.gt()-warm,a.kind(),a.port(),a.data(),a.source()));
        checks.replaceAll(c->new Check(c.gt()-warm,c.mode(),c.window(),c.expression(),c.source()));
        phase="timeline";
        var timeline=script=new JsonArray();
        feedbackClosed=false;
        t=0;
        for(var s:body) {
            if(s instanceof Block b && Set.of("setup","teardown").contains(b.kind())) continue;
            if(s instanceof Block b && b.kind().equals("timeline"))block(b.body(),null,null);
            else emit(List.of(s));
        }
        trials.add(new Trial(id,warm,t,List.copyOf(actions),List.copyOf(checks)));
        boolean dynamic=!stateWaits.isEmpty() || actions.stream().anyMatch(
                a->a.kind().equals("drive") && a.data().has("slot"));
        policies.add(id,obj("mode",dynamic?"feedback":"fixed","stateWaitChecks",stateWaits,
                "script",obj("setup",setup,"timeline",timeline)));
        feedbackClosed=false;
        phase="teardown";
        script=null;
        t=0;
        actions.clear();
        for(var s:body)if(s instanceof Block b && b.kind().equals("teardown")) {
            if(logicPorts!=null) {
                // Cleanup is outside the trial timeline. Preserve its declaration without issuing its actions.
                if(!b.body().isEmpty())pendingTeardown.add(obj("test",defs.name(bench),"trial",id,
                        "trialIndex",trials.size()-1,"stage",phase,"source",testSource(b),"reference",defs.text(b),
                        "status","pending","reason","NATIVE_REQUIRED teardown"));
                continue;
            }
            if(!conditions.has("teardown"))conditions.add("teardown",obj());
            block(b.body(),null,null);
            conditions.getAsJsonObject("teardown").add(id,obj("duration",t,"actions",actions));
        }
    }

    private int time(Expr e) {
        if(logicPorts!=null && live(e))throw error(e,"LOGIC_UNSUPPORTED","等待时长依赖运行时读数");
        int gt=ticks(value(e));
        if(gt<0)throw error(e,"NEGATIVE_DURATION",defs.text(e));
        return gt;
    }

    /** Keep ordinary locals scoped even in generated loops. An assignment to a surrounding
     * variable persists unless the current block introduced another binding of that name. */
    private void block(List<Stmt> body,String index,Object value) {
        var restore=new ArrayDeque<Runnable>();
        if (index!=null) {
            remember(restore,index);
            observations.remove(index);
            variables.remove(index);
            vars.put(index,value);
            if(Semantics.isV4())iterations.addLast(index+"="+value);
        }
        for (var s:body) {
            if (s instanceof Binding b) remember(restore,b.name());
            if (s instanceof Command c && c.kind().equals("observe")) remember(restore,c.name());
            emit(List.of(s));
        }
        while(!restore.isEmpty())restore.removeLast().run();
        if(index!=null && Semantics.isV4())iterations.removeLast();
    }

    private Blueprint.Source testSource(Stmt statement) {
        var site=source(statement,bench.name(),phase);
        if(iterations.isEmpty())return site;
        var chain=new ArrayList<>(site.chain());
        chain.addAll(iterations);
        return new Blueprint.Source(site.file(),site.line(),site.column(),site.start(),site.end(),site.path(),site.reason(),chain);
    }

    private void remember(Deque<Runnable> restore,String name) {
        preserve(restore,name,vars);
        preserve(restore,name,observations);
        preserve(restore,name,variables);
    }
    private static <T> void preserve(Deque<Runnable> restore,String name,Map<String,T> table) {
        T old=table.get(name);
        if (table.containsKey(name))restore.add(()->table.put(name,old));
        else restore.add(()->table.remove(name));
    }

    private boolean worldQuery(Expr e) {
        return e instanceof Call c && c.callee() instanceof Name name && name.name().equals("world")
                && !defs.visible(bench).containsKey("world");
    }

    private static boolean dutPosition(Expr e) {
        if(e instanceof Call c && c.callee() instanceof Member method && method.name().equals("at"))
            e=method.target();
        while(e instanceof Index || e instanceof Member)
            e=e instanceof Index i?i.target():((Member)e).target();
        return e instanceof Name n && n.name().equals("dut");
    }

    private Pos mountOffset(String part,Expr query) {
        Pos target=mounts.get(part);
        if(target==null)throw error(query,"MOUNT","world 需要已绑定的分区 "+part);
        Pos anchor=machine==null?Pos.ZERO:machine.parts().stream().filter(p->p.id().equals(part))
                .findFirst().orElseThrow(()->error(query,"PART",part)).anchor();
        return target.sub(anchor);
    }

    private Pos worldPosition(Expr address,Map<String,Object> scope) {
        if(logicPorts!=null)throw error(address,"LOGIC_UNSUPPORTED","求世界坐标需要安装后的布局");
        Cell where;
        if(dutPosition(address)) {
            if(address instanceof Call c && c.callee() instanceof Member m && m.name().equals("at"))
                address=new Index(m.target(),List.of(c.args().getFirst().value()),c.span());
            where=cell(address);
        } else where=new Cell(singlePart(address),Eval.pos(eval.eval(address,scope)));
        Pos result=where.pos.add(mountOffset(where.part,address));
        fixed("worldQueries",obj("part",where.part,"position",where.pos,"world",result));
        return result;
    }

    private static JsonObject coordinateExpression(String type,Pos pos) {
        var args=new JsonArray();
        for(int n:List.of(pos.x(),pos.y(),pos.z()))args.add(obj("op","const","value",Aggregates.encode(n)));
        return obj("op","builtin","name",type,"args",args);
    }

    private JsonObject worldExpression(Expr address) {
        if(!dutPosition(address) && live(address)) {
            var offset=mountOffset(singlePart(address),address);
            return obj("op","+","left",obj("op","coerce","type","Pos","arg",expression(address)),
                    "right",coordinateExpression("Vec",offset));
        }
        return coordinateExpression("Pos",worldPosition(address,vars));
    }

    private boolean live(Expr e) {
        if(worldQuery(e)) {
            var address=((Call)e).args().getFirst().value();
            return !dutPosition(address) && live(address);
        }
        return switch(e) {
            case Name n -> observations.containsKey(n.name()) || n.name().equals("dut");
            case Literal l -> false;
            case Call c -> live(c.callee()) || c.args().stream().anyMatch(a->live(a.value())) ||
                    c.callee() instanceof Name n && Set.of("blockAt","stateAt","quantity","entityCount","loaded","blockTicking","entityTicking","ordered",
                    "firstRise","firstFall","singleRise","heldHigh","heldAt","heldLow","history","rise","fall","atEvent",
                    "entered","killedIn","deliveredOnce","deathDrops","rate","naturalSpawns","newDeliveries").contains(n.name());
            case Member m -> live(m.target());
            case Index i -> live(i.target()) || i.indices().stream().anyMatch(this::live);
            case Cast c -> live(c.value());
            case Generic g -> live(g.target());
            case Unary u -> live(u.value());
            case Binary b -> live(b.left())||live(b.right());
            case Conditional c -> live(c.condition())||live(c.ifTrue())||live(c.ifFalse());
            case Match m -> live(m.subject())||m.arms().stream().anyMatch(a->live(a.value()));
            case Tuple t -> t.items().stream().anyMatch(this::live);
            case ArrayLiteral a -> a.items().stream().anyMatch(this::live);
            case Lambda l -> live(l.body());
        };
    }

    private JsonObject capture(Expr e,String type,Blueprint.Source src) {
        return capture(e,expression(e),type,src);
    }

    private JsonObject capture(Expr e,JsonObject code,String type,Blueprint.Source src) {
        if (phase.equals("teardown"))throw error(e,"TEST_PHASE","清理阶段尚不支持条件驱动");
        int slot=nextSlot++;
        var evaluated=type==null?obj("op","bind","arg",code):obj("op","coerce","type",eval.resolveType(type,vars),"arg",code);
        var data=obj("slot",slot,"expression",evaluated);
        if (guard!=null)data.add("when",guard);
        action(new Action(t,"evaluate","",data,src),false);
        return obj("op","slot","slot",slot);
    }

    private void bindLocal(Binding b,Blueprint.Source src) {
        if (b.kind().equals("entity")) { spawn(b,src);return; }
        if (b.value() instanceof Call c && key(c).equals("deathDrops")) {
            var declaration=expression(c);
            observations.put(b.name(),declaration);
            vars.remove(b.name());
            if(logicPorts!=null) {
                action(new Action(t,"settlement",b.name(),declaration,src),false);
                return;
            }
            instruction(obj("settlement",declaration,"source",src));
            return;
        }
        if (guard!=null || live(b.value())) {
            JsonObject ref=capture(b.value(),b.type(),src);
            observations.put(b.name(),ref);
            vars.remove(b.name());
        } else {
            Object v=eval.binding(b,vars);
            vars.put(b.name(),v);
            observations.remove(b.name());
        }
        if (b.kind().equals("var"))variables.put(b.name(),b.type());
        else variables.remove(b.name());
    }

    private void assignLocal(Assign a,Blueprint.Source src) {
        if (guard==null && !live(a.value()) && !live(a.target())) {
            eval.assign(a,vars,variables);
            return;
        }
        var compiler=new AssertionCompiler(defs,bench,vars,this::observation);
        var steps=new JsonArray();
        String key=compiler.writePath(a.target(),Set.of(),steps);
        if (!variables.containsKey(key)) throw error(a.target(),"TEST_ASSIGN","需要可写的局部变量");
        var previous=guard==null && steps.isEmpty()?null:expression(new Name(key,a.target().span()));
        var value=expression(a.value());
        String type=variables.get(key);
        if (!steps.isEmpty()) value=obj("op","update","target",previous,"path",steps,
                "type",type==null?null:eval.resolveType(type,vars),"value",value);
        var ref=capture(a.value(),value,type,src);
        if(guard!=null) ref=obj("op","select","condition",guard,"then",ref,"else",previous);
        observations.put(key,ref);
        vars.remove(key);
    }

    private void conditional(If statement,Blueprint.Source src) {
        if (guard==null && !live(statement.condition())) {
            block(bool(value(statement.condition()))?statement.thenBody():statement.elseBody(),null,null);
            return;
        }
        var outer=guard;
        var term=capture(statement.condition(),"Bool",src);
        guard=outer==null?term:obj("op","&&","left",outer,"right",term);
        block(statement.thenBody(),null,null);
        if (!statement.elseBody().isEmpty()) {
            var inverse=obj("op","!","arg",term);
            guard=outer==null?inverse:obj("op","&&","left",outer,"right",inverse);
            block(statement.elseBody(),null,null);
        }
        guard=outer;
    }

    private void drive(Drive d,Blueprint.Source location) {
        openAction();
        var target=d.target();
        String name=portLabel(target instanceof Index index?index.target():target);
        var channels=channels(target,name);
        boolean bundle=Signals.aggregate(name,channels);
        if (target instanceof Index index) {
            Object selection=value(index.indices().getFirst());
            if (selection instanceof Aggregates.RangeValue range) channels=Signals.select(channels,range);
            else {
                channels=List.of(channels.get(integer(selection)));
                bundle=false;
            }
        }
        boolean dynamic=guard!=null || live(d.value());
        String type=bundle?"Bits<"+channels.size()+">":Signals.payload(channels.getFirst());
        var slot=dynamic?capture(d.value(),type,location):null;
        if(dynamic)script.get(script.size()-1).getAsJsonObject().addProperty("needsOpen",true);
        Object v=dynamic?null:value(d.value());
        var bits=bundle && !dynamic?Signals.laneGroup(v,channels.size()):null;
        for (int i=0;i<channels.size();i++) {
            var p=channels.get(i);
            if("output".equals(p.direction()) || p.readonly()) throw error(d,"PORT_DIRECTION",p.name());
            var data=obj("payload",Signals.payload(p));
            if (dynamic) {
                data.add("slot",slot.get("slot"));
                if(bundle) {
                    data.addProperty("width",channels.size());
                    data.addProperty("lane",i);
                }
            } else {
                Object sample=bits==null?v:bits.slice(i,i+1);
                data.addProperty("value",Signals.strength(p,sample));
            }
            action(new Action(t,"drive",p.name(),data,location),true);
        }
    }

    private void openAction() {
        // Reading post seals this boundary. A subsequent positive wait already opens a new one.
        if (feedbackClosed) t=Math.incrementExact(t);
        feedbackClosed=false;
    }

    private void instruction(JsonObject step) {
        if (script==null) return;
        if (guard!=null) step.add("when",guard);
        script.add(step);
    }
    private void action(Action action,boolean needsOpen) {
        // Evaluation and observation can follow a post check without opening a new tick.
        if(logicPorts!=null && !needsOpen)action.data().addProperty("checksBefore",checks.size());
        instruction(obj("action",actions.size(),"needsOpen",needsOpen));
        actions.add(action);
    }

    private void group(List<Stmt> body) {
        int longest=0;
        var indices=new ArrayList<Integer>();
        for(var statement:body) {
            if (phase.equals("teardown"))throw error(statement,"TEST_PHASE","清理阶段不能声明验收断言");
            int window=0;
            String mode;
            JsonObject term;
            if(statement instanceof Expect x) {
                mode=x.mode();
                window=x.duration()==null?0:time(x.duration());
                if(mode.equals("always") && window==0)throw error(x,"EMPTY_INTERVAL","always 至少检查一刻");
                if(x.condition() instanceof Call call && key(call).equals("effective")) {
                    if(!mode.equals("eventually") || script==null || script.isEmpty())
                        throw error(x,"INPUT_EFFECT","异步激励需要先发出动作，再以 eventually effective(...) within 期限确认生效");
                    var previous=script.get(script.size()-1).getAsJsonObject();
                    int request=previous.has("action")?previous.get("action").getAsInt():-1;
                    if(request<0 || !Set.of("drive","inject","chunk").contains(actions.get(request).kind())
                            || !Objects.equals(previous.get("when"),guard))
                        throw error(x,"INPUT_EFFECT","请在对应的驱动、注入或区块请求后声明生效标志");
                    term=expression(call.args().getFirst().value()).deepCopy();
                    term.addProperty("inputEffect",true);
                    term.addProperty("inputAction",request);
                } else term=expression(x.condition());
                if(mode.equals("eventually"))stateWaits.add(checks.size());
            } else {
                mode="report";
                term=expression(((Command)statement).args().getFirst());
            }
            indices.add(checks.size());
            checks.add(new Check(t,mode,window,term,testSource(statement)));
            longest=Math.max(longest,window);
        }
        if(logicPorts!=null && indices.size()>1)for(int index:indices)
            if(checks.get(index).mode().equals("eventually"))
                waitGroupEnds.computeIfAbsent(trials.size(),k->new LinkedHashMap<>()).put(index,indices.getLast());
        instruction(obj("checks",indices));
        t=Math.addExact(t,longest);
        feedbackClosed=true;
    }

    private void emit(List<Stmt> items) {
        for(var s:items) {
            var location=testSource(s);
            try {
                switch(s) {
                    case Drive d -> drive(d,location);
                    case Block group when group.kind().equals("expectAll") -> group(group.body());
                    case Wait w -> {
                        int elapsed=time(w.duration());
                        instruction(obj("wait",elapsed));
                        if(elapsed>0)feedbackClosed=false;
                        t=Math.addExact(t,elapsed);
                    }
                    case Expect x -> group(List.of(x));
                    case Binding b -> bindLocal(b,location);
                    case Assign a -> assignLocal(a,location);
                    case If i -> conditional(i,location);
                    case For loop -> {
                        Object collection=value(loop.iterable());
                        if (collection instanceof Map<?,?> m) collection=m.keySet();
                        if(!(collection instanceof Iterable<?> iterable))throw error(loop,"LOOP","需要有限集合");
                        for(Object v:iterable) block(loop.body(),loop.name(),v);
                    }
                    case Command c -> {
                        switch(c.kind()) {
                            case "inject" -> inject(c,location);
                            case "report" -> group(List.of(c));
                            case "expr" -> effect((Call)c.args().getFirst(),location);
                            case "observe" -> {
                                if(c.name()==null)throw error(c,"OBSERVE","需要 as 观测名");
                                var stream=expression(c.args().getFirst());
                                if(LogisticsWait.contains(stream)) {
                                    stream.addProperty("subscription",c.name());
                                    action(new Action(t,"observe",c.name(),stream,location),false);
                                }
                                observations.put(c.name(),stream);
                            }
                            default -> throw error(c,"TEST_ACTION",defs.text(c));
                        }
                    }
                    default -> throw error(s,"TEST_PHASE",defs.text(s));
                }
            } catch(SyntaxError | WorkBudget.Stop err) { throw err; }
            catch(RuntimeException err) { throw error(s,"TEST_PLAN",err.getMessage()); }
        }
    }

    private record Cell(String part,Pos pos) {}
    private record Area(String part,Region region) {}

    private void fixed(String key,JsonObject target) {
        if(!fixedTargets.computeIfAbsent(key,ignored->new HashSet<>()).add(target))return;
        if(!deps.has(key))deps.add(key,new JsonArray());
        deps.getAsJsonArray(key).add(target.deepCopy());
    }

    private void fixedCell(Cell target,String instance,Pos local,String port) {
        var record=obj("part",target.part,"pos",target.pos);
        if(instance!=null && !instance.isEmpty())record.addProperty("instance",instance);
        if(local!=null)record.add("local",Json.GSON.toJsonTree(local));
        if(port!=null)record.addProperty("port",port);
        fixed("fixedTargets",record);
    }

    private void fixedHolder(Cell target) {
        if(machine==null)return;
        if(holderSlots==null) {
            holderSlots=new HashMap<>();
            for(var c:machine.cells())if(c.material() && profile.blockInfo(c.block()).blockEntity())
                holderSlots.put(new Cell(c.part(),c.pos()),new TreeSet<>());
            for(var holder:machine.blockEntities())if(holder.has("inventory")) {
                var at=new Cell(holder.get("part").getAsString(),Json.GSON.fromJson(holder.get("pos"),Pos.class));
                var slots=holderSlots.computeIfAbsent(at,ignored->new TreeSet<>());
                for(var item:holder.getAsJsonArray("inventory"))slots.add(item.getAsJsonObject().get("slot").getAsInt());
            }
        }
        if(holderSlots.containsKey(target))fixed("fixedTargets",obj("part",target.part,"pos",target.pos,"slots",holderSlots.get(target)));
    }

    private String reference(Expr e) {
        return switch(e) {
            case Name n when n.name().equals("dut") -> "";
            case Member m -> child(reference(m.target()),m.name());
            case Index i when i.indices().size()==1 -> reference(i.target())+"["+integer(value(i.indices().getFirst()))+"]";
            default -> throw error(e,"INSTANCE","需要 dut 或 dut 下的具名实例");
        };
    }

    private String singlePart(Node where) {
        if(machine==null)return Blueprint.MAIN;
        if(machine.parts().size()!=1)throw error(where,"PART","跨分区探针需要明确实例或分区名");
        return machine.parts().getFirst().id();
    }

    private static Region point(Pos pos) { return Region.box(pos,pos); }

    private Region coordinates(Index index) {
        var coords=index.indices();
        if(coords.size()==1) {
            var at=value(coords.getFirst());
            return at instanceof Region region?region:point(Eval.pos(at));
        }
        var keys=coords.stream().map(this::value).toList();
        int[] first=new int[3],last=new int[3];
        boolean contiguous=true;
        for(int axis=0;axis<3;axis++) {
            if(keys.get(axis) instanceof Aggregates.RangeValue range) {
                var series=range.progression();
                if(series.isEmpty())return Region.EMPTY;
                int step=integer(series.step());
                contiguous&=Math.abs(step)==1;
                first[axis]=integer(series.start());
                last[axis]=integer(series.end())-(series.inclusive()?0:Integer.signum(step));
            } else first[axis]=last[axis]=integer(keys.get(axis));
        }
        if(contiguous)return Region.box(new Pos(first[0],first[1],first[2]),new Pos(last[0],last[1],last[2]));
        var axes=new ArrayList<List<Integer>>();
        for(var axis:keys) {
            if(axis instanceof Aggregates.RangeValue range) {
                var meter=WorkBudget.current();
                if(meter!=null)meter.spend(WorkBudget.Kind.REGION,range.progression().length().longValueExact(),
                        "select probe grid "+index.span().location());
                var values=new ArrayList<Integer>();
                for(var item:range)values.add(integer(item));
                axes.add(values);
            } else axes.add(List.of(integer(axis)));
        }
        return Region.grid(axes.get(0),axes.get(1),axes.get(2));
    }

    private Area fixedArea(String part,Region local,Transform transform,String instance) {
        var placed=local.transform(transform);
        if(local.size()==1)fixedCell(new Cell(part,placed.min()),instance,local.min(),null);
        else fixed("fixedTargets",obj("part",part,"region",placed,"instance",instance,"localRegion",local));
        return new Area(part,placed);
    }

    private dev.rsl.space.SpaceIndex spaceIndex;

    private Area mappedInstance(Index index,String instance,Region local) {
        if(spaceIndex==null)spaceIndex=dev.rsl.space.SpaceIndex.of(machine);
        var matches=spaceIndex.bindings().stream().filter(r->instance.equals(r.path())).toList();
        if(matches.isEmpty())matches=spaceIndex.bindings().stream()
                .filter(r->instance.equals(r.path()+"."+r.sourcePart())).toList();
        if(matches.isEmpty())throw error(index.target(),"INSTANCE",instance);
        if(matches.size()!=1)throw error(index.target(),"PART",instance+" 需注明分区 "+matches.stream()
                .map(dev.rsl.space.SpaceIndex.Binding::sourcePart).toList());
        var target=matches.getFirst();
        var ancestors=new TreeMap<String,List<JsonObject>>(Comparator.comparingInt(String::length).reversed()
                .thenComparing(String::compareTo));
        var placements=machine.metadata().getAsJsonArray("instancePlacements");
        if(placements!=null)for(var value:placements) {
            var row=value.getAsJsonObject();
            if(!row.has("instance") || !target.destinationPart().equals(row.get("part").getAsString()))continue;
            String path=row.get("instance").getAsString();
            if(target.path().equals(path) || target.path().startsWith(path+"."))
                ancestors.computeIfAbsent(path,k->new ArrayList<>()).add(row);
        }
        String sourcePart=target.sourcePart();
        for(var candidates:ancestors.values()) {
            String source=sourcePart;
            var selected=candidates.stream().filter(row->source==null || !row.has("sourcePart")
                    || source.equals(row.get("sourcePart").getAsString())).toList();
            if(selected.isEmpty())selected=candidates;
            for(var row:selected)fixed("fixedPlacements",row);
            var first=selected.getFirst();
            sourcePart=selected.size()==1 && first.has("parentPart")?first.get("parentPart").getAsString():null;
        }
        return fixedArea(target.destinationPart(),local,target.transform(),instance);
    }

    private Area area(Expr e) {
        if(!(e instanceof Index index)) {
            if(e instanceof Member && machine!=null) {
                String name=reference(e);
                var areas=machine.metadata().getAsJsonObject("publicAreas");
                if(areas!=null && areas.has(name)) {
                    var subject=areas.getAsJsonObject(name).deepCopy();
                    subject.remove("source");
                    if(!deps.has("fixedAreas"))deps.add("fixedAreas",obj());
                    deps.getAsJsonObject("fixedAreas").add(name,subject);
                    return new Area(subject.get("part").getAsString(),Json.GSON.fromJson(subject.get("region"),Region.class));
                }
                var anchors=machine.metadata().getAsJsonObject("anchors");
                if(anchors!=null && anchors.has("") && anchors.getAsJsonObject("").getAsJsonObject("named").has(name)) {
                    var anchor=anchors.getAsJsonObject("").getAsJsonObject("named").get(name);
                    if(!deps.has("fixedAnchors"))deps.add("fixedAnchors",obj());
                    deps.getAsJsonObject("fixedAnchors").add(name,anchor.deepCopy());
                    return fixedArea(singlePart(e),point(Json.GSON.fromJson(anchor,Pos.class)),Transform.IDENTITY,"");
                }
                for(var p:machine.ports())if(p.name().equals(name)) {
                    fixedCell(new Cell(p.part(),p.pos()),null,null,name);
                    return new Area(p.part(),point(p.pos()));
                }
                throw error(e,"CELL","需要已知格位、锚点、公开区域或端口 "+name);
            }
            var at=value(e);
            return fixedArea(singlePart(e),at instanceof Region r?r:point(Eval.pos(at)),Transform.IDENTITY,"");
        }
        String instance=reference(index.target());
        var local=coordinates(index);
        if(instance.isEmpty())return fixedArea(singlePart(index),local,Transform.IDENTITY,instance);
        if(machine==null)throw error(e,"INSTANCE",instance);
        for(var part:machine.parts())if(part.id().equals(instance))
            return fixedArea(part.id(),local,Transform.IDENTITY,instance);
        if(machine.metadata().has("partBindings"))return mappedInstance(index,instance,local);
        // Legacy plans store placement transforms relative to the enclosing instance.
        var chain=new TreeMap<String,JsonObject>(Comparator.comparingInt(String::length).thenComparing(String::compareTo));
        var placements=machine.metadata().getAsJsonArray("instancePlacements");
        if(placements!=null)for(var element:placements) {
            var entry=element.getAsJsonObject();
            if(!entry.has("instance"))continue;
            String path=entry.get("instance").getAsString();
            if(instance.equals(path)||instance.startsWith(path+"."))chain.put(path,entry);
        }
        if(!chain.containsKey(instance))throw error(index.target(),"INSTANCE",instance);
        String part=chain.get(instance).get("part").getAsString();
        Transform pose=Transform.IDENTITY;
        for(var entry:chain.values()) {
            if(!part.equals(entry.get("part").getAsString()))throw error(e,"PART",instance);
            pose=pose.compose(Json.GSON.fromJson(entry.get("transform"),Transform.class));
            fixed("fixedPlacements",entry);
        }
        return fixedArea(part,local,pose,instance);
    }

    private Cell cell(Expr e) {
        var selected=area(e);
        if(selected.region.size()!=1)throw error(e,"INJECTION_POINT","投料需要明确一个落点");
        return new Cell(selected.part,selected.region.min());
    }

    private record Delivery(Cell cell,JsonObject details) {}
    private static boolean specificSlot(Expr e) {
        return e instanceof Index i && i.target() instanceof Member m && m.name().equals("slot");
    }
    private Delivery delivery(Expr requested,boolean fixedObservation) {
        var extra=obj();
        Expr holder=requested;
        if(specificSlot(requested)) {
            var index=(Index)requested;
            if(index.indices().size()!=1)throw error(requested,"SLOT","投料需要一个槽位索引");
            holder=((Member)index.target()).target();
            extra.addProperty("slot",integer(value(index.indices().getFirst())));
            if(holder instanceof Member && machine!=null) {
                String name=reference(holder);
                for(var entity:machine.entities())if(entity.has("name") && name.equals(entity.get("name").getAsString())) {
                    var cell=new Cell(entity.get("part").getAsString(),InjectionTarget.entityCell(entity));
                    extra.addProperty("holderId",entity.get("id").getAsString());
                    extra.addProperty("entityName",name);
                    extra.add("selection",obj("entityName",name));
                    return new Delivery(cell,extra);
                }
            }
        }
        Cell at=null;
        if(holder instanceof Index index && index.indices().size()==1 && index.target() instanceof Member && machine!=null) {
            String name=reference(index.target());
            var areas=machine.metadata().getAsJsonObject("publicAreas");
            if(areas!=null && areas.has(name)) {
                var region=areas.getAsJsonObject(name);
                int ordinal=integer(value(index.indices().getFirst()));
                var cells=Json.GSON.fromJson(region.get("region"),Region.class);
                if(ordinal<0 || ordinal>=cells.size())throw error(index,"INJECTION_POINT",name+" 选点序号超出范围 "+ordinal);
                var meter=WorkBudget.current();
                if(meter!=null)meter.spend(WorkBudget.Kind.REGION,(long)ordinal+1,"inject "+index.span().location());
                at=new Cell(region.get("part").getAsString(),InjectionTarget.point(cells,ordinal));
                var rule=obj("area",name,"ordinal",ordinal,"order","region");
                for(String f:List.of("owner","readonly"))if(region.has(f))rule.add(f,region.get(f));
                extra.add("selection",rule);
                if(fixedObservation)area(index.target());
            }
        }
        if(at==null)at=cell(holder);
        if(extra.has("slot")) {
            var placed=machine==null?Optional.<Blueprint.Cell>empty():machine.cell(at.part,at.pos);
            if(placed.isEmpty() || dev.rsl.space.InventoryRules.capacity(placed.get().block())<0)
                throw error(requested,"SLOT","需要容器或已命名的实体库存");
            extra.addProperty("holderId",placed.get().block());
            int slot=extra.get("slot").getAsInt();
            if(slot<0 || slot>=dev.rsl.space.InventoryRules.capacity(placed.get().block()))
                throw error(requested,"SLOT","槽位超出持有者容量 "+slot);
            if(!extra.has("selection"))fixed("fixedTargets",obj("part",at.part,"pos",at.pos,"slot",slot));
        }
        return new Delivery(at,extra);
    }

    private JsonObject logisticsArea(Expr e,boolean delivery) {
        if(specificSlot(e)) {
            var at=delivery(e,true);
            var result=obj("part",at.cell.part,"positions",List.of(at.cell.pos),"slot",at.details.get("slot"));
            if(at.details.has("entityName"))result.add("entityName",at.details.get("entityName"));
            else fixedHolder(at.cell);
            return result;
        }
        var selection=area(e);
        var positions=new JsonArray();
        for(var p:selection.region) {
            if(delivery)fixedHolder(new Cell(selection.part,p));
            positions.add(Json.GSON.toJsonTree(p));
        }
        return obj("part",selection.part,"positions",positions);
    }

    private String textValue(Expr e) {
        if(value(e) instanceof String s)return s;
        throw error(e,"STRING","需要字符串或注册名");
    }

    private void inject(Command c,Blueprint.Source source) {
        if(!(c.args().getFirst() instanceof Call payload) || !Set.of("stack","entity").contains(key(payload)))
            throw error(c,"INJECT","需要 stack(...) 或 entity(...)");
        var delivery=delivery(c.args().getLast(),false);
        inject(payload,c.name(),delivery.cell,delivery.details,source);
    }

    private void spawn(Binding b,Blueprint.Source source) {
        if(!(b.value() instanceof Call payload) || !key(payload).equals("spawn"))
            throw error(b,"SPAWN","需要 spawn(..., at = ...)");
        var at=payload.args().stream().filter(a->"at".equals(a.name())).findFirst()
                .orElseThrow(()->error(b,"SPAWN","缺少 at"));
        Cell target;
        if(at.value() instanceof Index || at.value() instanceof Member && isContact(at.value()))target=cell(at.value());
        else {
            Object location=value(at.value());
            if(location instanceof Eval.Point p) {
                target=new Cell(singlePart(at),new Pos((int)Math.floor(p.x()),(int)Math.floor(p.y()),(int)Math.floor(p.z())));
            } else target=new Cell(singlePart(at),Eval.pos(location));
            fixedCell(target,null,null,null);
        }
        inject(payload,b.name(),target,obj(),source);
    }

    private void inject(Call payload,String alias,Cell target,JsonObject location,Blueprint.Source source) {
        openAction();
        boolean stack=key(payload).equals("stack");
        if(!stack && location.has("slot"))throw error(payload,"SLOT","实体不能投放到物品槽");
        if(stack && !location.has("selection"))fixedHolder(target);
        var args=payload.args();
        if(args.isEmpty())throw error(payload,"INJECT","需要物品或实体类型");
        String id=textValue(args.getFirst().value());
        var data=obj("kind",stack?"stack":"entity","part",target.part,"pos",target.pos,"id",id);
        location.entrySet().forEach(e->data.add(e.getKey(),e.getValue()));
        var details=obj();
        Set<String> supplied=new HashSet<>();
        int count=1;
        for(int i=1;i<args.size();i++) {
            var a=args.get(i);
            String name=a.name();
            if(stack && i==1 && name==null)name="count";
            if(name==null)throw error(a,"INJECT","请指定参数名");
            if(!supplied.add(name))throw error(a,"INJECT","重复参数 "+name);
            if(stack && name.equals("count"))count=integer(value(a.value()));
            else if(!stack && name.equals("size")) {
                int size=integer(value(a.value()));
                if(size<1)throw error(a,"SIZE","实体尺寸必须为正");
                data.addProperty("size",size);
            } else if(name.equals("at") && key(payload).equals("spawn")) {
                if(!(a.value() instanceof Index) && !isContact(a.value()) && value(a.value()) instanceof Eval.Point p)
                    data.add("point",Json.GSON.toJsonTree(p));
            } else if(name.equals(stack?"components":"nbt")) {
                var entries=Json.GSON.toJsonTree(value(a.value()));
                if(!entries.isJsonObject())throw error(a,"INJECT","需要属性映射");
                for(var field:entries.getAsJsonObject().entrySet()) {
                    String key=field.getKey();
                    if(stack && !key.contains(":"))key="minecraft:"+key;
                    if(details.has(key))throw error(a,"INJECT","重复属性 "+key);
                    details.add(key,field.getValue());
                }
            } else {
                if(stack && !name.contains(":"))name="minecraft:"+name;
                if(details.has(name))throw error(a,"INJECT","重复属性 "+name);
                Object field=value(a.value());
                if(!stack && field instanceof Eval.Struct item && item.type().equals("ItemStack")) {
                    var record=Json.GSON.toJsonTree(item.fields()).getAsJsonObject();
                    SpatialRules.validateInventory(profile,record.get("id").getAsString(),record.get("count").getAsInt(),
                            record.has("components")?record.getAsJsonObject("components"):obj());
                    details.add(name,record);
                } else details.add(name,Json.GSON.toJsonTree(field));
            }
        }
        if(stack)SpatialRules.validateInventory(profile,id,count,details);
        else if(!profile.entities().contains(id))throw error(payload,"ENTITY_TYPE",id);
        data.addProperty("count",count);
        if(!details.isEmpty())data.add(stack?"components":"nbt",details);
        if(data.has("slot")) {
            var row=data.deepCopy();
            row.add("components",details);
            try { dev.rsl.space.InventoryRules.validate(profile,data.get("holderId").getAsString(),data.get("slot").getAsInt(),row); }
            catch(IllegalArgumentException ex) { throw error(payload,"INVENTORY_RANGE",ex.getMessage()); }
        }
        action(new Action(t,"inject",alias,data,source),true);
        if(alias!=null)observations.put(alias,obj("op","batch","name",alias));
    }

    private JsonObject expression(Expr e) {
        return new AssertionCompiler(defs,bench,vars,this::observation).compile(e);
    }

    private JsonObject observation(Expr e) {
        if(e instanceof Name n && observations.containsKey(n.name()))return observations.get(n.name());
        if(e instanceof Member m && m.name().equals("count") && m.target() instanceof Name n) {
            var batch=observations.get(n.name());
            if(batch!=null && batch.has("name") && (batch.get("name").getAsString().equals("deathDrops")
                    || batch.get("op").getAsString().equals("batch")))
                return obj("op","logistics","name","count","source",batch);
        }
        if(e instanceof Member m && Set.of("value","lastChange").contains(m.name()) && isContact(m.target()))
            return contact(m.target(),obj("op",m.name()));
        if(e instanceof Call call) {
            if (call.callee() instanceof Member m && m.name().equals("history") && isContact(m.target()))
                return contact(m.target(),obj("op","history","window",expression(call.args().getFirst().value())));
            if (!(call.callee() instanceof Name method)) return null;
            String fn=method.name();
            if (defs.visible(bench).containsKey(fn)) return null;
            if(logicPorts!=null && Set.of("world","blockAt","stateAt","quantity","entityCount","loaded","blockTicking",
                    "entityTicking","entered","killedIn","deathDrops","deliveredOnce","naturalSpawns","newDeliveries","rate").contains(fn))
                return obj("op",fn,"nativeOnly",true,"reference",defs.text(call));
            if(fn.equals("world"))return worldExpression(call.args().getFirst().value());
            if(fn.equals("rise") || fn.equals("fall"))return contact(call.args().getFirst().value(),obj("op",fn));
            if(fn.equals("singleRise")) {
                var args=arguments(call,"signal","tick");
                int tick=time(args.get("tick"));
                if(tick==0)throw error(call,"TICK_WINDOW","完整刻从 1gt 开始");
                return contact(args.get("signal"),obj("op","singleRise","tick",tick));
            }
            if(fn.equals("atEvent"))return obj("op","atEvent","event",expression(call.args().getFirst().value()),
                    "signal",contact(call.args().getLast().value(),obj("op","value")));
            var logistics=LogisticsCompiler.compile(call,this::expression,
                    x->logisticsArea(x,fn.equals("deliveredOnce") || fn.equals("newDeliveries")),this::textValue);
            if(logistics!=null) {
                if(logistics.has("item") && !profile.items().contains(logistics.get("item").getAsString()))
                    throw error(call,"ITEM_TYPE",logistics.get("item").getAsString());
                if(logistics.has("entity") && !profile.entities().contains(logistics.get("entity").getAsString()))
                    throw error(call,"ENTITY_TYPE",logistics.get("entity").getAsString());
                return logistics;
            }
            if(Set.of("blockAt","stateAt","quantity","entityCount","loaded","blockTicking","entityTicking").contains(fn)) {
                var args=call.args();
                if(args.isEmpty() || args.size()>(fn.equals("blockAt")?1:2) || args.size()==1 && fn.equals("stateAt"))
                    throw error(call,"PROBE",fn+" 的探针参数不正确");
                Area selected;
                try { selected=area(args.getFirst().value()); }
                catch (SyntaxError failure) {
                    // A coordinate that cannot be computed needs no physical probe. Preserve its
                    // computation failure only for the branch that actually requires the value.
                    if (failure.getCause()==null) throw failure;
                    return obj("op","evaluationError","message",failure.getMessage());
                }
                boolean aggregate=fn.equals("quantity") || fn.equals("entityCount");
                long count=selected.region.size();
                if(!aggregate && count!=1)throw error(call,"PROBE",fn+" 只接受一个格位");
                var meter=WorkBudget.current();
                if(count>1 && meter!=null)meter.spend(WorkBudget.Kind.REGION,count,"observe "+fn+" "+args.getFirst().span().location());
                var probe=obj("op",fn,"part",selected.part);
                var positions=new JsonArray();
                for(var pos:selected.region) {
                    var at=new Cell(selected.part,pos);
                    probes.add(at);
                    if(fn.equals("quantity"))fixedHolder(at);
                    positions.add(Json.GSON.toJsonTree(pos));
                }
                if(count==1)probe.add("pos",positions.get(0));
                else probe.add("positions",positions);
                if(args.size()>1) {
                    Expr filter=args.get(1).value();
                    String name=textValue(filter);
                    if(fn.equals("quantity") && !profile.items().contains(name))throw error(filter,"ITEM_TYPE",name);
                    if(fn.equals("entityCount") && !profile.entities().contains(name))throw error(filter,"ENTITY_TYPE",name);
                    probe.addProperty(switch(fn) {
                        case "quantity" -> "item";
                        case "entityCount" -> "entity";
                        default -> "property";
                    },name);
                }
                return probe;
            }
            if(fn.equals("ordered")) {
                if(call.args().size()<2)throw error(call,"ORDERED","需要至少两个事件");
                var events=new JsonArray();
                for(Arg arg:call.args()) {
                    if(!(arg.value() instanceof Call event) || !Set.of("rise","fall").contains(key(event)) || event.args().size()!=1)
                        throw error(arg,"ORDERED","需要 rise(dut.port) 或 fall(dut.port)");
                    events.add(contact(event.args().getFirst().value(),obj("kind",key(event))));
                }
                return obj("op","ordered","events",events);
            }
            if(fn.equals("firstRise")||fn.equals("firstFall")) {
                String wanted="any";
                Expr target=null;
                for (int i=0;i<call.args().size();i++) {
                    var arg=call.args().get(i);
                    if ("phase".equals(arg.name()) || i==1 && arg.name()==null) wanted=key(arg.value());
                    else target=arg.value();
                }
                if(target==null || !Set.of("pre","post","any").contains(wanted)) throw error(call,"EDGE",fn);
                return contact(target,obj("op",fn,"phase",wanted));
            }
            if(Set.of("heldHigh","heldAt","heldLow","history").contains(fn)) {
                var args=call.args();
                var held=contact(args.getFirst().value(),obj("op",fn.equals("history")?"history":"held",
                        "predicate",fn,"window",expression(args.getLast().value())));
                if(fn.equals("heldAt")) held.add("expectedExpr",expression(args.get(1).value()));
                return held;
            }
        }
        return null;
    }

    private static boolean isContact(Expr e) {
        while (e instanceof Index index) e=index.target();
        return e instanceof Member m && m.target() instanceof Name n && n.name().equals("dut");
    }
}
