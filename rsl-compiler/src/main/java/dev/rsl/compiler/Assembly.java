package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.compiler.Expansion.Frame;
import dev.rsl.lang.Ast;
import dev.rsl.profile.TargetProfile;
import dev.rsl.space.*;
import java.util.*;
import static dev.rsl.compiler.Expansion.*;
import static dev.rsl.compiler.Sources.error;
import static dev.rsl.core.Json.obj;

/** Spatial state local to a frame. Names here belong to the frame, not to the whole program. */
final class Assembly {
    static final class Partition {
        String dimension;
        boolean declared, independent;
        Ast.Span site;
        Pos anchor=Pos.ZERO, origin=Pos.ZERO, size;
        boolean explicitOrigin;
        final Map<String,Pos> named=new LinkedHashMap<>();
        final Map<String,Ast.Span> anchorSites=new LinkedHashMap<>();
        String selected;
        String up,forward;

        void declareAnchor(Ast.Anchor definition,Pos point) {
            String name=definition.name();
            if(anchorSites.putIfAbsent(name,definition.span())!=null)
                throw error(definition,"DUPLICATE_ANCHOR",name);
            named.put(name,point);
            if(definition.isDefault()) {
                if(selected!=null)throw error(definition,"MULTIPLE_DEFAULT_ANCHORS",selected+" 与 "+name);
                selected=name;
            }
        }

        void complete(Frame frame) {
            named.putAll(frame.named);
            if(anchorSites.size()==1)selected=anchorSites.keySet().iterator().next();
            if(anchorSites.size()>1 && selected==null)
                throw new dev.rsl.lang.SyntaxError(anchorSites.values().iterator().next(),
                        "DEFAULT_ANCHOR "+String.join(", ",anchorSites.keySet())+" 缺少唯一的 default anchor");
            anchor=selected==null?frame.anchor:named.get(selected);
            origin=frame.origin;
            explicitOrigin=frame.explicitOrigin;
            size=frame.size;
            up=frame.up;
            forward=frame.forward;
        }

        Partition exposed(Ast.Span site) {
            var copy=new Partition();
            copy.dimension=dimension;
            copy.independent=true;
            copy.site=site;
            copy.anchor=anchor;
            copy.origin=origin;
            copy.explicitOrigin=explicitOrigin;
            copy.size=size;
            copy.named.putAll(named);
            copy.anchorSites.putAll(anchorSites);
            copy.selected=selected;
            copy.up=up;
            copy.forward=forward;
            return copy;
        }
    }

    final Map<String,Partition> partitions=new LinkedHashMap<>();
    String inheritedDimension;
    boolean hasLocal, hasExplicit;
    transient boolean insidePart;

    Partition local(String id) {
        var part=partitions.computeIfAbsent(id,k->new Partition());
        if(!insidePart && !part.independent && !part.declared && inheritedDimension!=null)
            part.dimension=inheritedDimension;
        return part;
    }

    void ordinary(String id,Ast.Node site) {
        if(insidePart)return;
        if(hasExplicit)throw error(site,"PART_REQUIRED","本层已有显式分区，实物须放入目标 part");
        if(local(id).independent)throw error(site,"DUPLICATE_PART",id+" 已由独立映射占用");
        hasLocal=true;
    }

    Partition declare(String name,String dimension,Ast.Part site) {
        if(insidePart)throw error(site,"NESTED_PART","分区需声明在所属体内，不能嵌套 part 块");
        if(hasLocal)throw error(site,"PART_REQUIRED","已有本地实物，显式分区不能与根级实物混放");
        hasExplicit=true;
        var part=new Partition();
        part.declared=true;
        part.dimension=dimension;
        part.site=site.span();
        if(partitions.putIfAbsent(name,part)!=null)throw error(site,"DUPLICATE_PART",name);
        return part;
    }

    String dimension(String id) {
        var value=partitions.get(id);
        return value!=null && value.dimension!=null?value.dimension:inheritedDimension;
    }

    void complete(Frame frame) {
        if(hasLocal || partitions.isEmpty()) {
            var part=local(frame.part);
            part.complete(frame);
            frame.anchor=part.anchor;
        } else if(partitions.size()==1) {
            var only=partitions.values().iterator().next();
            frame.anchor=only.anchor;
            frame.named.putAll(only.named);
        }
    }

    // Keep the original state and composed basis until the final installation. A later turn
    // can make a horizontal-only device valid again even if this frame has no matching state.
    record Placement(Map<String,String> state,Transform transform,String pending,boolean unknown,Ast.Span source) {}
    final Map<Address,Placement> poses=new LinkedHashMap<>();

    static boolean upright(Transform t) {
        return t.xAxis().equals(Transform.IDENTITY.xAxis()) && t.yAxis().equals(Transform.IDENTITY.yAxis())
                && t.zAxis().equals(Transform.IDENTITY.zAxis());
    }

    record Moved(Blueprint.Cell cell,Placement placement) {}
    record Overlap(Moved proposed,String alias,Ast.Span source) {}
    record Consent(String kind,String part,String left,String right,Region first,Region second,
                   Transform leftPose,Transform rightPose,Ast.Span site,String obligation) {}
    final List<Overlap> overlaps=new ArrayList<>();
    final List<Consent> agreements=new ArrayList<>();
    final Map<Address,Set<String>> coOwners=new LinkedHashMap<>();
    final List<Consent> motionSharing=new ArrayList<>();

    void inherit(Assembly child,Piece piece) {
        child.coOwners.forEach((address,owners)->{
            var at=new Address(piece.destination(address.part()),piece.pose(address.part()).at(address.pos()));
            coOwners.computeIfAbsent(at,k->new LinkedHashSet<>()).addAll(owners);
        });
        for(var item:child.motionSharing) {
            var p=piece.pose(item.part);
            motionSharing.add(new Consent(item.kind,piece.destination(item.part),item.left,item.right,
                    item.first.transform(p),item.second.transform(p),p.compose(item.leftPose),p.compose(item.rightPose),
                    item.site,item.obligation));
        }
    }

    private static String location(Blueprint.Cell cell) {
        var source=cell.origin();
        return cell.owner()+(source==null?"":" "+source.file()+":"+source.line()+":"+source.column());
    }

    private static boolean linked(Frame frame,Address key,String owner) {
        if(frame.probes.containsKey(key))return true;
        for(var data:frame.blockEntities)
            if(key.part().equals(data.get("part").getAsString()) && key.pos().equals(Json.GSON.fromJson(data.get("pos"),Pos.class))
                    && (!data.has("owner") || owner.equals(data.get("owner").getAsString())))return true;
        for(var port:frame.internal.values())
            if(key.part().equals(port.part()) && key.pos().equals(port.pos()) && owner.equals(port.owner()))return true;
        return false;
    }

    void resolve(Frame frame,Expansion expansion) {
        if(overlaps.isEmpty() && agreements.isEmpty())return;
        var permits=new LinkedHashMap<Consent,Region>();
        var checks=new LinkedHashMap<String,JsonObject>();
        for(var item:expansion.metadata.getAsJsonArray("obligations")) {
            var record=item.getAsJsonObject();
            checks.put(record.get("id").getAsString(),record);
        }
        for(var permit:agreements) {
            var first=permit.first.transform(frame.ownerPose(permit.left).compose(permit.leftPose.inverse()));
            var second=permit.second.transform(frame.ownerPose(permit.right).compose(permit.rightPose.inverse()));
            Region common=first.intersect(second);
            if(common.isEmpty())throw new dev.rsl.lang.SyntaxError(permit.site,"SHARING_POSITION "+permit.left+" 与 "+permit.right+" 未重叠");
            var check=checks.get(permit.obligation);
            check.add("region",Json.GSON.toJsonTree(common));
            if(permit.kind.equals("sharedRegion"))motionSharing.add(new Consent(permit.kind,permit.part,
                    permit.left,permit.right,first,second,permit.leftPose,permit.rightPose,permit.site,permit.obligation));
            permits.put(permit,common);
        }
        var satisfied=new HashSet<Consent>();
        for(var overlap:overlaps) {
            var proposed=overlap.proposed.cell;
            var key=new Address(proposed.part(),proposed.pos());
            var existing=frame.cells.get(key);
            if(existing==null)throw new dev.rsl.lang.SyntaxError(overlap.source,
                    "SHARING_OWNER "+key.part()+"/"+key.pos().key()+" 共享或替换后未保留任何持有者");
            var owners=coOwners.computeIfAbsent(key,k->new LinkedHashSet<>());
            owners.add(existing.owner());
            Consent authorizer=null;
            for(var permit:permits.entrySet()) {
                var request=permit.getKey();
                if(!request.part.equals(key.part()) || !permit.getValue().contains(key.pos()))continue;
                if((owners.contains(request.left) && proposed.owner().equals(request.right)) ||
                        (owners.contains(request.right) && proposed.owner().equals(request.left))) {
                    authorizer=request;
                    break;
                }
            }
            String detail=key.part()+"/"+key.pos().key()+" "+location(existing)+" 与 "+location(proposed);
            boolean air=existing.block().equals(Blueprint.AIR) && proposed.block().equals(Blueprint.AIR);
            if(authorizer==null && !air)throw new dev.rsl.lang.SyntaxError(overlap.source,"CONFLICT "+detail+" 未声明共享或替换");
            if(authorizer!=null)satisfied.add(authorizer);
            if(authorizer!=null && authorizer.kind.equals("replacesCell")) {
                String removed=authorizer.right;
                if(owners.size()>1 || existing.block().equals(Blueprint.RESERVED) || proposed.block().equals(Blueprint.RESERVED)
                        || linked(frame,key,removed))
                    throw new dev.rsl.lang.SyntaxError(authorizer.site,"ATTACHED_BINDING "+detail+" 被替换的一方仍有绑定、初装或空间保护");
                if(proposed.owner().equals(authorizer.left)) {
                    frame.cells.put(key,proposed);
                    frame.inheritedCells.put(key,overlap.alias);
                    if(overlap.proposed.placement==null)poses.remove(key);
                    else poses.put(key,overlap.proposed.placement);
                }
                coOwners.remove(key);
            } else {
                boolean reservation=authorizer!=null && authorizer.kind.equals("sharedRegion")
                        && existing.block().equals(Blueprint.RESERVED) && proposed.block().equals(Blueprint.RESERVED);
                if(!air && !reservation && (authorizer==null || !authorizer.kind.equals("sharedCell")
                        || !existing.block().equals(proposed.block()) || !existing.state().equals(proposed.state())
                        || !SpatialRules.shareable(expansion.profile,existing)
                        || linked(frame,key,existing.owner()) || linked(frame,key,proposed.owner())))
                    throw new dev.rsl.lang.SyntaxError(overlap.source,"UNSHAREABLE "+detail+" 必须为无独立身份且状态一致的静态格");
                owners.add(proposed.owner());
                if(!expansion.metadata.has("shared"))expansion.metadata.add("shared",new JsonArray());
                expansion.metadata.getAsJsonArray("shared").add(obj("path",frame.path,"part",key.part(),"pos",key.pos(),
                        "owners",owners,"sources",List.of(existing.sources(),proposed.sources()),
                        "condition",authorizer==null?null:authorizer.obligation));
            }
        }
        for(var agreement:agreements)if(!agreement.kind.equals("sharedRegion")) {
            if(!satisfied.contains(agreement))throw new dev.rsl.lang.SyntaxError(agreement.site,
                    "SHARING_OWNER "+agreement.left+" 与 "+agreement.right+" 未同时持有目标格");
            checks.get(agreement.obligation).addProperty("status","PASS");
        }
        agreements.clear();
        overlaps.clear();
    }

    record Orientation(Map<String,String> current,Placement placement) {}

    static Orientation orient(TargetProfile profile, Blueprint.Cell cell, Transform pose, Placement old, Ast.Span source) {
        var input=old==null?cell.state():old.state;
        var combined=old==null?pose:pose.compose(old.transform);
        var current=input;
        Placement placed=null;
        if(cell.material() && !upright(combined)) {
            String pending=null;
            boolean unknown=profile.rule(cell.block(),"transform")!=TargetProfile.Rule.STATIC;
            try { current=profile.transform(cell.block(),input,combined::vector); }
            catch(IllegalArgumentException ex) { pending=ex.getMessage(); }
            if(!input.isEmpty() || pending!=null)
                placed=new Placement(input,combined,pending,unknown,source);
        }
        return new Orientation(current,placed);
    }

    Moved transform(TargetProfile profile,Frame parent,Blueprint.Cell cell,Transform pose,String target,Ast.Node declaration) {
        var result=orient(profile,cell,pose,poses.get(new Address(cell.part(),cell.pos())),declaration.span());
        var sources=upright(pose)?cell.sources():parent.rotatedSources(cell.sources(),pose);
        return new Moved(new Blueprint.Cell(target,pose.at(cell.pos()),cell.block(),result.current,cell.owner(),sources),result.placement);
    }

    /** Fixed slice of an already merged multi-part instance, in the receiving coordinates.
     * The solver uses one local frame per independent part, so these ports share the
     * actual destination while the stored per-source transformations remain intact. */
    static Blueprint projected(Frame parent,Piece piece,String name,String id,List<Blueprint.Cell> edits,
                               String design,String profile) {
        var nested=piece.frame();
        var solids=nested.entities.isEmpty()?nested.occupied:nested.structural;
        Region occupied=project(piece,id,solids),moving=project(piece,id,nested.running);
        var cells=new ArrayList<Blueprint.Cell>();
        for(var cell:edits) {
            cells.add(new Blueprint.Cell(Blueprint.MAIN,cell.pos(),cell.block(),cell.state(),cell.owner(),cell.sources()));
            if(!occupied.contains(cell.pos()))occupied=occupied.union(Region.box(cell.pos(),cell.pos()));
        }
        var ports=new ArrayList<Blueprint.Port>();
        parent.internal.forEach((label,p)->{
            if(label.startsWith(name+".") && id.equals(p.part()))ports.add(new Blueprint.Port(
                    label.substring(name.length()+1),p.direction(),p.type(),Blueprint.MAIN,p.pos(),p.face(),
                    p.owner(),p.aggregate(),p.lane(),p.readonly()));
        });
        var entities=attachments(parent.entities,nested.path,id);
        var tiles=attachments(parent.blockEntities,nested.path,id);
        boolean entityOnly=occupied.isEmpty();
        if(entityOnly)for(var entity:entities)occupied=occupied.union(SpatialRules.entityBounds(entity));
        if(occupied.isEmpty())throw error(piece.placement(),"NO_PHYSICAL_SIZE",nested.path+"."+id);
        var run=occupied.union(moving);
        var item=new Blueprint.Part(Blueprint.MAIN,Objects.requireNonNullElse(parent.assembly.dimension(id),"minecraft:overworld"),
                Pos.ZERO,occupied.min(),occupied.max(),run.min(),run.max());
        return new Blueprint(Json.id("piece"),design,profile,name,List.of(item),cells,ports,entities,tiles,
                obj("entityOnly",entityOnly,"fixedBounds",fixedSlice(piece,id)));
    }

    static Region fixedBounds(Frame frame,String id) {
        var spec=frame.assembly.partitions.get(id);
        if(spec!=null && spec.size!=null)return Region.fixed(spec.size,spec.origin);
        var result=Region.EMPTY;
        for(var piece:frame.pieces.values())result=result.union(fixedSlice(piece,id));
        return result;
    }

    static Region fixedSlice(Piece piece,String id) {
        if(piece.mapping().isEmpty()) {
            if(!piece.part().equals(id))return Region.EMPTY;
            return fixedBounds(piece.frame(),id).transform(piece.transform());
        }
        Region result=Region.EMPTY;
        for(var entry:piece.mapping().entrySet())if(id.equals(entry.getValue().destination()))
            result=result.union(fixedBounds(piece.frame(),entry.getKey()).transform(entry.getValue().transform()));
        return result;
    }

    static Region project(Piece piece,String id,Map<String,Region> areas) {
        Region result=Region.EMPTY;
        for(var entry:areas.entrySet())if(id.equals(piece.destination(entry.getKey())))
            result=result.union(entry.getValue().transform(piece.pose(entry.getKey())));
        return result;
    }

    static List<JsonObject> attachments(List<JsonObject> source,String path,String id) {
        return attachments(source,path,id,true);
    }

    static List<JsonObject> attachments(List<JsonObject> source,String path,String id,boolean descendants) {
        var result=new ArrayList<JsonObject>();
        for(var attachment:source) {
            if(!id.equals(attachment.get("part").getAsString()))continue;
            var owner=attachment.get("owner").getAsString();
            if(!owner.equals(path) && !(descendants && owner.startsWith(path+".")))continue;
            var local=attachment.deepCopy();
            local.addProperty("part",Blueprint.MAIN);
            result.add(local);
        }
        return result;
    }

    void pending(Frame root,JsonObject metadata) {
        var unresolved=new JsonArray();
        poses.forEach((address,state)->{
            var cell=root.cells.get(address);
            if(cell==null || state.pending==null)return;
            unresolved.add(obj("part",address.part(),"pos",address.pos(),"owner",cell.owner(),
                    "block",cell.block(),"state",state.state,"transform",state.transform,"unknown",state.unknown,
                    "message",state.pending,"source",state.source,"origin",cell.origin()));
        });
        if(!unresolved.isEmpty())metadata.add("installation",unresolved);
    }
}
