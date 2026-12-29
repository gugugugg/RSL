package dev.rsl.compiler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.lang.Ast.*;
import dev.rsl.lang.SyntaxError;
import dev.rsl.profile.TargetProfile;
import dev.rsl.space.Transform;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Installation properties can be decided only against the final, composed mount. */
final class InstallationRequirements {
    private InstallationRequirements() {}

    /** Keep ordinary site predicates together. Split just the conjunctions containing an installation test. */
    static List<Stmt> terms(Stmt statement, Map<String,Object> variables) {
        if (!(statement instanceof Command c) || !c.kind().equals("expr") || c.args().isEmpty()
                || !(c.args().getFirst() instanceof Binary binary) || !Set.of("&&","and").contains(binary.op()))
            return List.of(statement);
        if (!containsInstallation(binary,variables)) return List.of(statement);
        var parts=new ArrayList<Stmt>();
        for (var side : List.of(binary.left(),binary.right()))
            parts.addAll(terms(new Command(c.kind(),c.name(),List.of(side),side.span()), variables));
        return parts;
    }

    private static boolean containsInstallation(Expr e,Map<String,Object> variables) {
        if(e instanceof Binary b) {
            if(Set.of("&&","and").contains(b.op()))
                return containsInstallation(b.left(),variables) || containsInstallation(b.right(),variables);
            return b.left() instanceof Name n && !variables.containsKey(n.name()) &&
                    Set.of("minecraft","loader").contains(n.name()) && Set.of("==","!=").contains(b.op());
        }
        return e instanceof Call c && c.callee() instanceof Name n && n.name().equals("orientationSensitive");
    }

    static JsonObject capture(Stmt statement,Function<Expr,Object> value,Map<String,Object> variables) {
        if (!(statement instanceof Command c) || !c.kind().equals("expr") || c.args().isEmpty()) return null;
        Expr expression = c.args().getFirst();
        if (expression instanceof Binary comparison && comparison.left() instanceof Name n
                && containsInstallation(expression,variables))
            return Json.obj("field",n.name(),"operator",comparison.op(),"value",value.apply(comparison.right()));
        if (!(expression instanceof Call call) || !(call.callee() instanceof Name name)
                || !name.name().equals("orientationSensitive")) return null;
        String up = null, forward = null;
        for (var arg:call.args()) {
            var position = arg.name()==null ? (arg==call.args().getFirst() ? "up":"forward") : arg.name();
            var direction = String.valueOf(value.apply(arg.value()));
            if (position.equals("up")) up=direction;
            else forward=direction;
        }
        if (Pos.dir(up).dot(Pos.dir(forward))!=0)
            throw Sources.error(call,"INSTALLATION_ORIENTATION","up 与 forward 须垂直");
        var expected=Transform.placement(Pos.ZERO,Pos.ZERO,up,forward,null);
        return Json.obj("field","orientation","up",up,"forward",forward,"right",expected.direction("+X"));
    }

    static void verify(JsonArray checks, AssemblyIndex index,TargetProfile profile) {
        for (var item:checks) {
            var check=item.getAsJsonObject();
            if (!"installation".equals(AssemblyIndex.text(check,"operation"))) continue;
            String path=AssemblyIndex.text(check,"path");
            var site=Json.GSON.fromJson(check.get("source"),Span.class);
            var dependency=check.getAsJsonObject("dependency");
            var field=dependency.get("field").getAsString();
            var proof=Json.obj("minecraft",profile.minecraft(),"loader",profile.loader());
            if (field.equals("orientation")) {
                var binding=index.find(path,AssemblyIndex.text(check,"part"));
                if (binding==null) throw new SyntaxError(site,"INSTALLATION_ORIENTATION 无法解析安装层 "+path);
                var pose=binding.transform();
                proof.addProperty("right",pose.direction("+X"));
                proof.addProperty("up",pose.direction("+Y"));
                proof.addProperty("forward",pose.direction("+Z"));
                for (var axis:Set.of("up","forward","right")) {
                    if (!dependency.get(axis).equals(proof.get(axis)))
                        throw new SyntaxError(site,"INSTALLATION_ORIENTATION "+path+" 安装要求 "+dependency+"，实际 "+proof);
                }
            } else {
                boolean equal=proof.get(field).equals(dependency.get("value"));
                if (equal!=dependency.get("operator").getAsString().equals("=="))
                    throw new SyntaxError(site,"INSTALLATION_VERSION "+path+" 目标要求 "+dependency+"，实际 "+proof);
            }
            check.add("installationProof",proof);
            check.addProperty("status","PASS");
        }
    }
}
