package dev.rsl.compiler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Eval;

import java.util.*;

import static dev.rsl.compiler.Sources.key;
import static dev.rsl.core.Json.obj;

/** Freeze the evaluated arguments while instance parameters and named regions are still in scope. */
final class SiteRequirements {
    private static final Set<String> FIELDS=Set.of("dimension","biome","seed","difficulty","weather","naturalSpawning",
            "daylightCycle","mobSpawning","simulationDistance","viewDistance","time","randomTickSpeed","isSlimeChunk","loaded");
    private final Map<String,Object> vars;
    private final Eval eval;
    private final Sources defs;
    private final Decl owner;
    private SiteRequirements(Map<String,Object> vars,Eval eval,Sources defs,Decl owner) {
        this.vars=vars; this.eval=eval; this.defs=defs; this.owner=owner;
    }

    static JsonArray lower(Stmt stmt,Map<String,Object> vars,Eval eval,Sources defs,Decl owner) {
        var terms=new JsonArray();
        if(stmt instanceof Command cmd && cmd.kind().equals("expr")) {
            var compiler=new SiteRequirements(vars,eval,defs,owner);
            compiler.lower(cmd.args().getFirst(),"self",0,Integer.MAX_VALUE,terms);
        }
        return terms;
    }
    private void lower(Expr expr,String area,int from,int until,JsonArray terms) {
        if(expr instanceof Binary b && Set.of("&&","and").contains(b.op())) {
            lower(b.left(),area,from,until,terms);
            lower(b.right(),area,from,until,terms);
            return;
        }
        if(expr instanceof Call call && call.args().size()==2) {
            var a=call.args().getFirst().value();
            var b=call.args().getLast().value();
            switch(key(call)) {
                case "during" -> {
                    if(eval.eval(a,vars) instanceof Eval.Range r && r.time() && r.step()==1) {
                        int hi=r.inclusive()?Math.addExact(r.hi(),1):r.hi();
                        lower(b,area,Math.max(from,r.lo()),Math.min(until,hi),terms);
                    } else terms.add(obj("field","unsupported"));
                    return;
                }
                case "everyChunk" -> {
                    lower(b,key(a),from,until,terms);
                    return;
                }
                case "inBiome" -> {
                    terms.add(term("biome",key(a),"==",List.of(literal(b)),from,until));
                    return;
                }
            }
        }
        var flat=mentionsWorld(expr)?worldTerm(expr,area,from,until):leaf(expr,area,from,until);
        terms.add(flat==null?obj("field","unsupported"):flat);
    }
    private String literal(Expr e) {
        String text=String.valueOf(eval.eval(e,vars));
        return switch(text) {
            case "minecraft:nether" -> "minecraft:the_nether";
            case "minecraft:end" -> "minecraft:the_end";
            default -> text;
        };
    }
    private JsonObject term(String field,String area,String op,List<String> allowed,int from,int until) {
        return obj("field",switch(field) {
            case "isSlimeChunk" -> "slimeChunk";
            case "mobSpawning" -> "naturalSpawning";
            default -> field;
        },"region",area,"op",op,"allowed",allowed,"fromGt",from,"untilGt",until);
    }
    private boolean mentionsWorld(Expr e) {
        return switch(e) {
            case Name n -> false;
            case Literal l -> false;
            case Call c -> c.callee() instanceof Name n && n.name().equals("world") && !defs.visible(owner).containsKey("world")
                    || mentionsWorld(c.callee()) || c.args().stream().anyMatch(a->mentionsWorld(a.value()));
            case Member m -> mentionsWorld(m.target());
            case Index i -> mentionsWorld(i.target()) || i.indices().stream().anyMatch(this::mentionsWorld);
            case Unary u -> mentionsWorld(u.value());
            case Binary b -> mentionsWorld(b.left()) || mentionsWorld(b.right());
            case Generic g -> mentionsWorld(g.target());
            case Cast x -> mentionsWorld(x.value());
            case Conditional x -> mentionsWorld(x.condition()) || mentionsWorld(x.ifTrue()) || mentionsWorld(x.ifFalse());
            case ArrayLiteral l -> l.items().stream().anyMatch(this::mentionsWorld);
            case Tuple t -> t.items().stream().anyMatch(this::mentionsWorld);
            case Match m -> mentionsWorld(m.subject()) || m.arms().stream().anyMatch(a->mentionsWorld(a.value()));
            case Lambda l -> mentionsWorld(l.body());
        };
    }

    private JsonObject worldTerm(Expr expr,String area,int from,int until) {
        if(expr instanceof Binary b && mentionsWorld(b.left())!=mentionsWorld(b.right())) {
            var scalar=worldComparison(b,area,from,until);
            if(scalar!=null)return scalar;
        }
        var points=new JsonArray();
        var evaluator=new AssertionCompiler(defs,owner,vars,node->{
            if(!(node instanceof Call))return null;
            var point=coordinate(node);
            if(point==null)return null;
            int index=points.size();
            points.add(dev.rsl.core.Json.GSON.toJsonTree(point.position));
            return obj("op","slot","slot",index);
        });
        var row=term("world.expression",area,"==",List.of("true"),from,until);
        row.add("expression",evaluator.compile(expr));
        row.add("localPoints",points);
        return row;
    }

    private record Coordinate(dev.rsl.core.Pos position,String axis) {}

    private Coordinate coordinate(Expr e) {
        String axis="pos";
        if(e instanceof Member member && Set.of("x","y","z").contains(member.name())) {
            e=member.target();
            axis=member.name();
        }
        if(!(e instanceof Call call) || !(call.callee() instanceof Name name) || !name.name().equals("world"))
            return null;
        var value=eval.eval(call.args().getFirst().value(),vars);
        if(value instanceof dev.rsl.space.Region cells) {
            if(cells.size()!=1)throw Sources.error(e,"WORLD_POSITION","world 需要单个格位");
            value=cells.min();
        }
        return new Coordinate(Eval.pos(value),axis);
    }

    private JsonObject worldComparison(Binary b,String area,int from,int until) {
        if(!Set.of("==","!=","<","<=",">",">=").contains(b.op()))return null;
        var left=coordinate(b.left());
        var right=coordinate(b.right());
        if(left==null && right==null)return null;
        var point=left==null?right:left;
        if(left!=null && right!=null)return null;
        Object comparison=eval.eval(left==null?b.left():b.right(),vars);
        String value=point.axis.equals("pos")?Eval.pos(comparison).key():String.valueOf(comparison);
        String operation=left!=null?b.op():switch(b.op()) {
            case "<" -> ">";
            case ">" -> "<";
            case "<=" -> ">=";
            case ">=" -> "<=";
            default -> b.op();
        };
        var item=term("world."+point.axis,area,operation,List.of(value),from,until);
        item.add("localPoint",dev.rsl.core.Json.GSON.toJsonTree(point.position));
        return item;
    }

    private JsonObject leaf(Expr e,String area,int from,int until) {
        if(e instanceof Name n && FIELDS.contains(n.name()) && !vars.containsKey(n.name()))
            return term(n.name(),area,"==",List.of("true"),from,until);
        if(e instanceof Call call && call.args().size()==1) {
            String name=switch(key(call)) {
                case "loaded","isLoaded" -> "loaded";
                case "blockTicking","entityTicking" -> key(call);
                case "isSlimeChunk" -> "slimeChunk";
                default -> "";
            };
            if(!name.isEmpty())return term(name,key(call.args().getFirst().value()),"==",List.of("true"),from,until);
        }
        if(e instanceof Unary u && Set.of("!","not").contains(u.op())) {
            var row=leaf(u.value(),area,from,until);
            if(row==null)return null;
            if(row.get("op").getAsString().equals("==")) { row.addProperty("op","!="); return row; }
        }
        if(e instanceof Binary b) {
            if(Set.of("||","or").contains(b.op())) {
                var left=leaf(b.left(),area,from,until);
                var right=leaf(b.right(),area,from,until);
                if(left==null || right==null || !left.get("field").equals(right.get("field"))
                        || !Objects.equals(left.get("localPoint"),right.get("localPoint"))
                        || !left.get("region").equals(right.get("region")) || !left.get("op").equals(right.get("op"))
                        || !left.get("op").getAsString().equals("=="))return null;
                left.getAsJsonArray("allowed").addAll(right.getAsJsonArray("allowed"));
                return left;
            }
            if(b.left() instanceof Name n && FIELDS.contains(n.name()) && !vars.containsKey(n.name())
                    && Set.of("==","!=","<",">","<=",">=").contains(b.op())) {
                if(b.right() instanceof Name r && FIELDS.contains(r.name()) && !vars.containsKey(r.name()))return null;
                return term(n.name(),area,b.op(),List.of(literal(b.right())),from,until);
            }
        }
        return null;
    }
}
