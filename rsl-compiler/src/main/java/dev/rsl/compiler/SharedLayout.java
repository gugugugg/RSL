package dev.rsl.compiler;

import dev.rsl.compiler.Expansion.Address;
import dev.rsl.compiler.Expansion.Frame;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.Cell;
import dev.rsl.core.Pos;
import dev.rsl.lang.Ast;
import dev.rsl.lang.SyntaxError;
import dev.rsl.profile.TargetProfile;
import dev.rsl.route.Layout;
import dev.rsl.space.Region;
import dev.rsl.space.PortOffset;
import dev.rsl.space.Transform;
import java.util.*;

/** Translate named agreements to local coordinates of solver fragments. A candidate
 * must satisfy the agreement before the solver can rank it. Only the selected poses
 * are then projected into the compiler's ownership and attachment checks. */
final class SharedLayout implements Layout.CellClaims {
    private record Key(String instance,Pos local) {}
    private record Side(String instance,String owner,Region local,Cell cell,Assembly.Placement basis) {
        Transform pose(Map<String,Transform> poses) {
            return instance.isEmpty()?Transform.IDENTITY:poses.get(instance);
        }
        boolean matches(String alias) { return instance.equals(alias) || instance.isEmpty() && owner.equals(alias); }
    }
    private record Match(Assembly.Consent rule,Side first,Side second) {}

    private final Frame frame;
    private final TargetProfile profile;
    private final String part;
    private final List<Match> matches=new ArrayList<>();
    private final List<OffsetConstraint> offsets=new ArrayList<>();
    private final Set<Key> hidden=new HashSet<>();
    private final Set<Pos> open=new HashSet<>();

    SharedLayout(Frame frame,TargetProfile profile,String part,Map<String,Blueprint> fragments,List<Cell> fixed,
                 Map<String,Map<Pos,Assembly.Placement>> bases) {
        this.frame=frame;
        this.profile=profile;
        this.part=part;
        for(var rule:frame.assembly.agreements) {
            if(!part.equals(rule.part()))continue;
            boolean region=rule.kind().equals("sharedRegion");
            var first=side(rule.left(),rule.first(),rule.leftPose(),rule.site(),region,fragments,fixed,bases);
            var second=side(rule.right(),rule.second(),rule.rightPose(),rule.site(),region,fragments,fixed,bases);
            matches.add(new Match(rule,first,second));
            if(!region)hidden.add(new Key(second.instance,second.local.min()));
        }
    }

    private Side side(String owner,Region selected,Transform atDeclaration,Ast.Span site,boolean dynamic,
                      Map<String,Blueprint> fragments,List<Cell> fixed,Map<String,Map<Pos,Assembly.Placement>> bases) {
        String name=owner.equals(frame.path)?"":frame.containingPiece(frame.path.isEmpty()?owner:owner.substring(frame.path.length()+1));
        if(name==null || !name.isEmpty() && !fragments.containsKey(name))
            throw new SyntaxError(site,"SHARING_OWNER "+owner+" 不在分区 "+part);
        var selection=selected.transform(frame.ownerPose(owner).compose(atDeclaration.inverse()));
        var piece=frame.pieces.get(name);
        if(piece!=null && !piece.placement().mode().equals("parts"))selection=selection.transform(piece.transform().inverse());
        if(dynamic)return new Side(name,owner,selection,null,null);
        Pos local=selection.min();
        var contents=name.isEmpty()?fixed:fragments.get(name).cells();
        var cell=contents.stream().filter(c->owner.equals(c.owner()) && local.equals(c.pos())).findFirst()
                .orElseThrow(()->new SyntaxError(site,"SHARING_OWNER "+owner+" 没有给出 "+part+"/"+local.key()));
        var basis=name.isEmpty()?frame.assembly.poses.get(new Address(part,local)):bases.get(name).get(local);
        return new Side(name,owner,selection,cell,basis);
    }

    @Override public boolean omitted(String instance,Pos local) {
        return !hidden.isEmpty() && hidden.contains(new Key(instance,local));
    }

    void offsets(com.google.gson.JsonArray obligations) {
        for(var item:obligations) {
            var row=item.getAsJsonObject();
            if(!row.has("measurements") || !frame.path.equals(row.get("path").getAsString())
                    || !part.equals(row.get("part").getAsString()))continue;
            for(var value:row.getAsJsonArray("measurements")) {
                var measurement=value.getAsJsonObject();
                if(PortOffset.isOffset(measurement))offsets.add(new OffsetConstraint(frame,row,measurement));
            }
        }
    }

    @Override public void check(Map<String,Transform> poses) {
        for(var offset:offsets)offset.check(poses);
        for(var match:matches) {
            var x=match.first.pose(poses);
            var y=match.second.pose(poses);
            if(x==null || y==null)continue;
            var rule=match.rule;
            if(match.first.local.transform(x).intersect(match.second.local.transform(y)).isEmpty())
                throw new IllegalArgumentException("SHARING_POSITION "+rule.left()+" 与 "+rule.right()+" 未重叠");
            if(rule.kind().equals("sharedCell")) {
                var left=match.first.cell;
                var right=match.second.cell;
                var a=Assembly.orient(profile,left,x,match.first.basis,rule.site());
                var b=Assembly.orient(profile,right,y,match.second.basis,rule.site());
                if(!left.block().equals(right.block()) || !a.current().equals(b.current()))
                    throw new IllegalArgumentException("UNSHAREABLE "+rule.left()+" 与 "+rule.right()+" 安装状态不一致");
            }
        }
    }

    @Override public boolean shareRegion(String a,String b,Pos at,Map<String,Transform> poses) {
        for(var match:matches)if(match.rule.kind().equals("sharedRegion") &&
                (match.first.matches(a) && match.second.matches(b) || match.first.matches(b) && match.second.matches(a))) {
            var x=match.first.pose(poses);
            var y=match.second.pose(poses);
            if(x!=null && y!=null && match.first.local.contains(x.inverse().at(at)) && match.second.local.contains(y.inverse().at(at)))
                return true;
        }
        return false;
    }

    /** Restore the second claim on an already solved cell for Assembly.resolve.
     * In particular the solver may not erase a previous binding or installed inventory. */
    void begin(List<Cell> fixed) {
        frame.assembly.overlaps.removeIf(o->part.equals(o.proposed().cell().part()));
        for(var c:fixed)skip("",c,Transform.IDENTITY,frame.assembly.poses.get(new Address(part,c.pos())));
    }

    boolean skip(String alias,Cell cell,Transform pose,Assembly.Placement basis) {
        Pos pos=pose.at(cell.pos());
        if(!omitted(alias,cell.pos()) && (cell.material() || open.add(pos)))return false;
        var source=alias.isEmpty()?frame.decl.span():frame.pieces.get(alias).placement().span();
        var state=Assembly.orient(profile,cell,pose,basis,source);
        var moved=new Cell(part,pos,cell.block(),state.current(),cell.owner(),frame.rotatedSources(cell.sources(),pose));
        frame.assembly.overlaps.add(new Assembly.Overlap(new Assembly.Moved(moved,state.placement()),alias,source));
        return true;
    }
}
