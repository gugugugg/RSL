package dev.rsl.history;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Immutable L1 cursor over a particular recorded trial. An action event precedes
 * the corresponding post sample, a world event the following pre sample. */
public final class RunTimeline {
    public record Point(String stage,int gt,String phase,int sequence,JsonObject data) {
        public boolean event() { return sequence>0; }
        public long boundary() { return 2L*gt+(samplePhase().equals("post")?1:0); }
        private static boolean post(String phase) { return phase.equals("post")||phase.equals("action"); }
        public String samplePhase() { return event()?TrialArchive.samplePhase(data,phase):phase; }
        public boolean matches(String filter) {
            return filter.isBlank() || filter.equals(samplePhase()) || filter.equals(event()?phase:post(phase)?"action":"tick");
        }
    }
    private static final Comparator<Point> ORDER=Comparator.comparingInt((Point p)->p.stage.equals("setup")?0:1)
            .thenComparingLong(Point::boundary).thenComparingInt(p->p.event()?p.sequence:Integer.MAX_VALUE);
    private final JsonObject identity=new JsonObject();
    private final List<Point> points=new ArrayList<>();
    private final String trial;
    private final boolean includeSetup;
    private final Point focus;
    private final int position;
    public final int from,to,offset,limit;
    public final String phase;

    public static String text(JsonObject data,String key) {
        return data!=null && data.has(key) && !data.get(key).isJsonNull()?data.get(key).getAsString():"";
    }
    public static int number(JsonObject data,String key,int fallback) {
        return data!=null && data.has(key)?data.get(key).getAsInt():fallback;
    }
    public static JsonArray rows(JsonObject data,String key) {
        return data!=null && data.has(key)&&data.get(key).isJsonArray()?data.getAsJsonArray(key):new JsonArray();
    }
    /** Short form: trial@12:post or trial@12:tick#41. Output cursors include
     * identities so replaying them against another run fails explicitly. */
    public static JsonObject parse(JsonElement cursor) {
        if(cursor==null)return obj();
        if(cursor.isJsonObject())return cursor.getAsJsonObject().deepCopy();
        String s=cursor.getAsString();
        var result=obj();
        int at=s.lastIndexOf('@');
        if(at>=0) {
            result.addProperty("trial",s.substring(0,at));
            s=s.substring(at+1);
        }
        var seq=s.split("#",-1);
        if(seq.length==2)result.addProperty("seq",Integer.parseInt(seq[1]));
        var terms=seq[0].split(":",-1);
        if(terms.length>2 || seq.length>2)throw new IllegalArgumentException("INVALID_CURSOR "+s);
        if(!terms[0].isBlank())result.addProperty("gt",Integer.parseInt(terms[0].replaceFirst("gt$","")));
        if(terms.length>1)result.addProperty("phase",terms[1]);
        return result;
    }
    private static final List<String> IDENTITY_KEYS=List.of("runId","candidateId","fixtureId","specId","designId","profileId","planId");
    private static void verifyRecord(JsonObject report,JsonObject cursor) {
        for(String key:IDENTITY_KEYS)
            if(cursor.has(key) && !Objects.equals(cursor.get(key),report.get(key)))
                throw new IllegalArgumentException("TRACE_EVIDENCE_MISMATCH "+key);
    }
    public static JsonObject choose(JsonObject report,JsonObject raw,JsonObject args) {
        var cursor=parse(args.get("cursor"));
        verifyRecord(report,cursor);
        String wanted=text(args,"trial");
        if(!text(cursor,"trial").isEmpty()) {
            if(!wanted.isBlank()&&!wanted.equals(text(cursor,"trial")))throw new IllegalArgumentException("CURSOR_TRIAL_MISMATCH");
            wanted=text(cursor,"trial");
        }
        int sequence=number(args,"event",number(cursor,"seq",0));
        JsonObject found=null;
        for(var e:rows(raw,"trials")) {
            var row=e.getAsJsonObject();
            if(!wanted.isEmpty() && !wanted.equals(text(row,"id")))continue;
            if(sequence>0 && rows(row,"events").asList().stream().noneMatch(item->
                    number(item.getAsJsonObject(),"seq",0)==sequence))continue;
            if(found==null)found=row;
            else if(sequence>0)throw new IllegalArgumentException("AMBIGUOUS_EVENT "+sequence+" 请选择 trial");
        }
        if(found==null)throw new IllegalArgumentException(sequence>0?"MISSING_EVENT "+sequence:"UNKNOWN_TRIAL "+wanted);
        return found;
    }

    public RunTimeline(JsonObject report,JsonObject run,JsonObject args) {
        var request=parse(args.get("cursor"));
        verifyRecord(report,request);
        for(String key:IDENTITY_KEYS)if(report.has(key))identity.add(key,report.get(key));
        trial=text(run,"id");
        boolean stats="stats".equals(text(args,"view"));
        includeSetup=text(request,"stage").equals("setup") || number(request,"gt",0)<0 ||
                number(args,"from",0)<0 || (!stats && !args.has("from"));
        from=number(args,"from",includeSetup?Integer.MIN_VALUE:0);to=number(args,"to",Integer.MAX_VALUE);
        offset=number(args,"offset",0);limit=number(args,"limit",Integer.MAX_VALUE);
        phase=text(args,"phase");
        if(from>to || offset<0 || limit<1 || !Set.of("","tick","action","pre","post").contains(phase))
            throw new IllegalArgumentException("INVALID_WINDOW 相位、区间或分页不合法");
        boolean hasSetup=run.has("setupSamples")&&!rows(run,"setupSamples").isEmpty();
        for(String key:List.of("setupSamples","events","samples"))for(var e:rows(run,key)) {
            var row=e.getAsJsonObject();
            int gt=row.get("gt").getAsInt();
            if(hasSetup && key.equals("samples") && gt<0)continue;
            String stage=text(row,"stage");
            if(stage.isBlank())stage=key.equals("setupSamples")||gt<0?"setup":"timeline";
            points.add(new Point(stage,gt,text(row,"phase"),key.equals("events")?number(row,"seq",-1):-1,row));
        }
        points.sort(ORDER);
        if(args.has("event")) {
            if(request.has("seq") && !request.get("seq").equals(args.get("event")))
                throw new IllegalArgumentException("CURSOR_EVENT_MISMATCH");
            request.add("seq",args.get("event"));
        }
        int seq=number(request,"seq",0);
        int gt=number(request,"gt",0);
        String requestedPhase=text(request,"phase");
        String stage=text(request,"stage");
        boolean exact=request.has("gt")||request.has("seq");
        boolean event=seq!=0 || Set.of("action","tick").contains(requestedPhase);
        int selected=-1;
        var firstVisible=-1;
        for(int i=0;i<points.size();i++) {
            var p=points.get(i);
            if(!includes(p))continue;
            if(!stage.isBlank()&&!p.stage.equals(stage))continue;
            if(request.has("gt") && p.gt!=gt || seq!=0 && p.sequence!=seq)continue;
            if(!requestedPhase.isEmpty()&&!p.phase.equals(requestedPhase))continue;
            boolean selectEvents=event || !exact && Set.of("action","tick").contains(phase);
            if(p.event()!=selectEvents)continue;
            if(stage.isEmpty() && p.stage.equals("setup") && p.gt==0 && seq==0)continue;
            if(firstVisible<0)firstVisible=i;
            if(exact || args.has("from") || p.gt>=0) { selected=i;break; }
        }
        if(selected<0)selected=firstVisible;
        if(selected<0 && exact)throw new IllegalArgumentException("CURSOR_NOT_RECORDED "+request);
        position=selected;focus=selected<0?null:points.get(selected);
    }
    public String trial() { return trial; }
    public boolean includes(Point point) {
        return (includeSetup || !point.stage.equals("setup")) && point.gt>=from && point.gt<=to && point.matches(phase);
    }
    public List<Point> points() { return Collections.unmodifiableList(points); }
    public Point focus() { return focus; }
    public JsonObject cursor(Point point) {
        var cursor=identity.deepCopy();
        cursor.addProperty("trial",trial);cursor.addProperty("stage",point.stage);
        cursor.addProperty("gt",point.gt);cursor.addProperty("phase",point.phase);
        if(point.event())cursor.addProperty("seq",point.sequence);
        return cursor;
    }
    public JsonObject envelope(String view) {
        return envelope(view,ignored->true);
    }
    public JsonObject envelope(String view,java.util.function.Predicate<Point> visible) {
        var result=identity.deepCopy();
        result.addProperty("view",view);result.addProperty("trial",trial);
        if(focus!=null) {
            result.add("cursor",cursor(focus));
            for(int d:List.of(-1,1))for(int j=position+d;j>=0 && j<points.size();j+=d) {
                var p=points.get(j);
                if(!includes(p)||!visible.test(p))continue;
                result.add(d<0?"previousCursor":"nextCursor",cursor(p));break;
            }
        }
        return result;
    }
    public void page(JsonObject result,String key,JsonArray filtered) {
        int begin=Math.min(offset,filtered.size()),end=(int)Math.min((long)begin+limit,filtered.size());
        var page=new JsonArray();
        for(int i=begin;i<end;i++)page.add(filtered.get(i));
        result.add(key,page);result.addProperty("offset",offset);result.addProperty("total",filtered.size());
        if(end<filtered.size())result.addProperty("next",end);
    }
}
