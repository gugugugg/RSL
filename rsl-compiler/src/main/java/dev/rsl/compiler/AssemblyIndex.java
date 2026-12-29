package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.compiler.Expansion.Frame;
import dev.rsl.core.*;
import dev.rsl.lang.Ast;
import dev.rsl.space.*;
import dev.rsl.space.SpaceIndex.Binding;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** One composed installation per (instance path, source partition). A multi-part wrapper has no universal pose. */
final class AssemblyIndex {
    private final Map<String,Map<String,Binding>> bindings=new LinkedHashMap<>();
    private final Map<String,Frame> frames=new LinkedHashMap<>();
    private final Map<String,SpaceIndex.Identity> identities=new LinkedHashMap<>();
    private final Frame root;

    AssemblyIndex(Frame root) {
        this.root=root;
        for(String part:root.occupied.keySet())visit(root,part,part,Transform.IDENTITY,"root",root.decl.span(),true);
    }

    private void visit(Frame frame,String source,String destination,Transform pose,String mode,Ast.Span site,boolean ownsPart) {
        // An "as" forwards the child's partition. An "into" leaves the host in charge.
        if(ownsPart)identities.put(destination,new SpaceIndex.Identity(frame.path,source));
        frames.put(frame.path,frame);
        var row=new Binding(frame.path,source,destination,pose,mode,Json.GSON.toJsonTree(site).getAsJsonObject());
        bindings.computeIfAbsent(frame.path,k->new LinkedHashMap<>()).put(source,row);
        for(var piece:frame.pieces.values()) {
            for(String part:piece.frame().occupied.keySet()) {
                if(!source.equals(piece.destination(part)))continue;
                var mapping=piece.mapping().get(part);
                visit(piece.frame(),part,destination,pose.compose(piece.pose(part)),
                        mapping==null?piece.placement().mode():mapping.mode(),
                        mapping==null?piece.placement().span():mapping.site(),
                        ownsPart && mapping!=null && mapping.mode().equals("as"));
            }
        }
    }

    Binding find(String path,String part) {
        var table=bindings.get(path);
        if(table==null)return null;
        var value=table.get(part);
        return value==null && table.size()==1?table.values().iterator().next():value;
    }

    static String text(JsonObject row,String field) {
        var value=row.get(field);
        return value==null || value.isJsonNull()?"":value.getAsString();
    }

    Binding project(JsonObject row,String path) {
        String id=text(row,"part");
        var binding=find(path,id);
        if(binding!=null && !binding.destinationPart().equals(id)) {
            row.addProperty("localPart",id);
            row.addProperty("part",binding.destinationPart());
        }
        if(row.has("toPart")) {
            var other=find(path,text(row,"toPart"));
            if(other!=null)row.addProperty("toPart",other.destinationPart());
        }
        return binding;
    }

    private void constrainDimensions(JsonObject sections,JsonObject row,String target,Map<String,List<String>> assumptions) {
        var section=sections.getAsJsonObject(target);
        var candidates=section.getAsJsonArray("allowedDimensions");
        var applied=assumptions.computeIfAbsent(target,k->new ArrayList<>());
        var declaration=root.assembly.partitions.get(target);
        if(applied.isEmpty() && declaration!=null && declaration.dimension!=null)
            applied.add(declaration.dimension+(declaration.site==null?"":" @ "+declaration.site.location()));
        int n=0;
        for(var group:row.getAsJsonArray("predicates")) {
            String condition=row.getAsJsonArray("conditions").get(n++).getAsString();
            for(var raw:group.getAsJsonArray()) {
                var term=raw.getAsJsonObject();
                if(!"dimension".equals(text(term,"field")) || !Set.of("==","!=").contains(text(term,"op"))
                        || term.get("fromGt").getAsInt()>=term.get("untilGt").getAsInt())continue;
                var location=row.has("conditionSources")?row.getAsJsonArray("conditionSources").get(n-1):row.get("source");
                var source=Json.GSON.fromJson(location,Ast.Span.class);
                var values=term.getAsJsonArray("allowed");
                boolean include="==".equals(text(term,"op"));
                applied.add((text(row,"instance")+" "+condition).trim()+" @ "+source.location());
                candidates.asList().removeIf(x->values.contains(x)!=include);
                if(candidates.isEmpty())throw new dev.rsl.lang.SyntaxError(source,
                        "PART_DIMENSION "+target+" 没有共同允许的维度，限制来自 "+String.join("、",applied));
            }
        }
    }

    void geometry(Expansion expansion,List<Blueprint.Part> parts) {
        var sections=new JsonObject();
        for(var part:parts) {
            String id=part.id();
            var section=root.assembly.partitions.get(id);
            var named=section==null?root.named:section.named;
            boolean bound=section!=null && section.dimension!=null;
            var dimensions=bound?List.of(part.dimension()):expansion.profile.dimensions().stream().sorted().toList();
            var mappings=new JsonArray();
            for(var table:bindings.values())for(var binding:table.values())
                if(binding.destinationPart().equals(id))mappings.add(Json.GSON.toJsonTree(binding));
            sections.add(id,obj("partId",id,"name",id,"identity",identities.get(id),"dimension",part.dimension(),"dimensionBound",bound,
                    "allowedDimensions",dimensions,"anchor",part.anchor(),"named",named,
                    "origin",part.min().scale(-1),"mappings",mappings));
        }
        var metadata=expansion.metadata;
        metadata.add("partBindings",sections);
        var assumptions=new LinkedHashMap<String,List<String>>();
        if(metadata.has("requires"))for(var item:metadata.getAsJsonArray("requires")) {
            var row=item.getAsJsonObject();
            String path=text(row,"instance");
            var frame=frames.get(path);
            var binding=project(row,path);
            if(binding==null)continue;
            var areas=new JsonObject();
            var self=frame.occupied.get(binding.sourcePart());
            if(self!=null)areas.add("self",frame.regionBounds(self,binding.transform()));
            for(var child:frame.pieces.entrySet()) {
                Region projected=Region.EMPTY;
                for(var region:child.getValue().frame().occupied.entrySet()) {
                    var sub=find(child.getValue().frame().path,region.getKey());
                    if(sub!=null && sub.destinationPart().equals(binding.destinationPart()))
                        projected=projected.union(region.getValue().transform(sub.transform()));
                }
                if(!projected.isEmpty())areas.add(child.getKey(),frame.regionBounds(projected,Transform.IDENTITY));
            }
            if(row.has("capturedRegions"))row.getAsJsonObject("capturedRegions").entrySet().forEach(entry->{
                var box=entry.getValue().getAsJsonObject();
                var captured=box.has("cells")?Json.GSON.fromJson(box.get("cells"),Region.class):
                        Region.box(Json.GSON.fromJson(box.get("min"),Pos.class),Json.GSON.fromJson(box.get("max"),Pos.class));
                areas.add(entry.getKey(),frame.regionBounds(captured,binding.transform()));
            });
            if(row.has("predicates"))constrainDimensions(sections,row,binding.destinationPart(),assumptions);
            if(row.has("predicates"))for(var conditions:row.getAsJsonArray("predicates"))
                for(var raw:conditions.getAsJsonArray()) {
                    var term=raw.getAsJsonObject();
                    WorldCondition.project(term,binding.transform());
                }
            row.add("regions",areas);
        }
        for(var link:expansion.links) {
            String path=text(link,"instance");
            project(link,path);
            for(var side:List.of("from","to"))
                if(link.has(side))link.addProperty(side,Sources.child(path,text(link,side)));
        }
        for(var record:expansion.placements)if(record.has("instance")) {
            var row=find(text(record,"instance"),record.has("sourcePart")?text(record,"sourcePart"):text(record,"part"));
            if(row==null)continue;
            if(record.has("part"))record.add("parentPart",record.get("part"));
            record.addProperty("sourcePart",row.sourcePart());
            record.addProperty("part",row.destinationPart());
            record.add("worldTransform",Json.GSON.toJsonTree(row.transform()));
        }
        if(metadata.has("shared"))for(var shared:metadata.getAsJsonArray("shared")) {
            var row=shared.getAsJsonObject();
            var pose=project(row,text(row,"path"));
            if(pose!=null)row.add("worldPos",Json.GSON.toJsonTree(pose.transform().at(Json.GSON.fromJson(row.get("pos"),Pos.class))));
        }
    }
}
