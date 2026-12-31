package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.project.ProjectArchive;

import java.io.*;
import java.lang.ref.SoftReference;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.Arguments.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Sparse, run-local access to original readings used by the judge. The optional
 * file stores just the referenced rows, once each, in seek order. No caller
 * supplies a path, offset or byte count. A cold open reconstructs the table
 * during independent verification and compares each referenced record. An old
 * archive without an index stays read-only.
 */
final class RunIndex {
    private RunIndex() {}
    private static final String INDEX="evidence.rsi";
    private static final byte[] HEADER="RSL evidence/1\n".getBytes(UTF_8);
    private static final Map<Path,SoftReference<Snapshot>> CACHE=
        Collections.synchronizedMap(new LinkedHashMap<>(16,.75f,true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Path,SoftReference<Snapshot>> e) {
                return size()>16;
            }
        });

    record Series(int trial, String trialId, String name, String coverage, JsonObject coverageDetail, List<Row> rows) {}
    record Row(int gt, int throughGt, long offset, int length, int checksum, JsonObject inline) {
        boolean inRange(int from,int to) { return gt!=Integer.MIN_VALUE&&gt<=to&&throughGt>=from; }
    }
    record Snapshot(String binding, String indexStamp, JsonObject sections, List<Series> table,
                    String source, long bytes, RequirementReview.Replay requirements) {}
    record Open(Snapshot data, boolean hit, long verificationBytes, long verifiedIndexBytes) {}

    // The fields below are populated only while materializing a single member.
    static final class Builder {
        private final List<Selection> selected=new ArrayList<>();
        private final Map<Integer,String> trials=new HashMap<>();
        private long inspected;
        private RequirementReview.Replay requirements;
        void trial(int index,String id) { trials.put(index,id); }
        private final JsonObject sections=obj("problems",List.of(),"metrics",List.of(),
            "conditions",List.of(),"gaps",List.of());
        private record Selection(int trial,String name,String coverage,JsonObject detail,List<JsonObject> rows) {}

        void add(String section,JsonObject value) { sections.getAsJsonArray(section).add(value); }

        void attach(JsonObject target,int trial,String name,List<JsonObject> records,String coverage) {
            attach(target,trial,name,records,coverage,null);
        }

        void attach(JsonObject target,int trial,String name,List<JsonObject> records,
                    String coverage,JsonObject coverageDetail) {
            if(records.isEmpty()) return;
            target.addProperty("_evidenceIndex",selected.size());
            target.addProperty("recordCount",records.size());
            selected.add(new Selection(trial,name,coverage,coverageDetail,List.copyOf(records)));
        }

        private Snapshot finish(Path dir,String binding,boolean publish) throws IOException {
            Path index=dir.resolve(INDEX);
            if(!publish && !Files.isRegularFile(index,LinkOption.NOFOLLOW_LINKS))
                return inline(binding,stamp(index),"ORIGINAL");
            if(selected.isEmpty())return inline(binding,stamp(index),"NO_REFERENCED_ROWS");
            Path tmp=null;
            var table=new ArrayList<Series>();
            long offset=HEADER.length;
            try {
                if(publish)tmp=Files.createTempFile(dir,".evidence-",".tmp");
                try(var output=publish?new BufferedOutputStream(Files.newOutputStream(tmp)):null;
                    var input=publish?null:new BufferedInputStream(Files.newInputStream(index))) {
                    if(publish)output.write(HEADER);
                    else if(!Arrays.equals(HEADER,read(input,HEADER.length)))
                        return inline(binding,stamp(index),"INDEX_MISMATCH");
                    var seen=new IdentityHashMap<JsonObject,Row>();
                    for(var s:selected) {
                        var rows=new ArrayList<Row>();
                        for(var item:s.rows) {
                            var row=seen.get(item);
                            if(row==null) {
                                byte[] bytes=Json.GSON.toJson(item).getBytes(UTF_8);
                                if(publish) { output.write(bytes);output.write('\n'); }
                                else if(!Arrays.equals(bytes,read(input,bytes.length)) || next(input)!='\n')
                                    return inline(binding,stamp(index),"INDEX_MISMATCH");
                                row=new Row(tick(item,"gt","fromGt"),tick(item,"throughGt","toGt","gt","fromGt"),offset,bytes.length,checksum(bytes),null);
                                seen.put(item,row);
                                offset+=bytes.length+1L;
                            }
                            rows.add(row);
                        }
                        table.add(new Series(s.trial,trials.get(s.trial),s.name,s.coverage,s.detail,rows));
                    }
                    if(!publish && next(input)!=-1)return inline(binding,stamp(index),"INDEX_MISMATCH");
                }
                if(publish)Files.move(tmp,index,StandardCopyOption.REPLACE_EXISTING);
                return new Snapshot(binding,stamp(index),sections,table,"INDEX",offset,requirements);
            } catch(IOException failure) {
                // Cache availability cannot change a native verdict.
                return inline(binding,stamp(index),"INDEX_UNAVAILABLE");
            } finally {
                if(tmp!=null)Files.deleteIfExists(tmp);
            }
        }

        private int next(InputStream in)throws IOException {
            int value=in.read();
            if(value!=-1)inspected++;
            return value;
        }
        private byte[] read(InputStream in,int length)throws IOException {
            byte[] data=in.readNBytes(length);
            inspected+=data.length;
            return data;
        }
        private static int tick(JsonObject row,String... names) {
            for(String name:names) {
                var access=row.get(name);
                if(access!=null&&access.isJsonPrimitive()&&access.getAsJsonPrimitive().isNumber())return access.getAsInt();
            }
            return Integer.MIN_VALUE;
        }

        private Snapshot inline(String binding,String stamp,String source) {
            var table=new ArrayList<Series>();
            for(var s:selected) {
                var rows=new ArrayList<Row>();
                for(var raw:s.rows)rows.add(new Row(tick(raw,"gt","fromGt"),tick(raw,"throughGt","toGt","gt","fromGt"),0,0,0,raw));
                table.add(new Series(s.trial,trials.get(s.trial),s.name,s.coverage,s.detail,rows));
            }
            return new Snapshot(binding,stamp,sections,table,source,0,requirements);
        }
    }

    private static int checksum(byte[] bytes) {
        var crc=new java.util.zip.CRC32C();
        crc.update(bytes,0,bytes.length);
        return (int)crc.getValue();
    }
    static String id(String kind,String material) {
        return kind+"-"+UUID.nameUUIDFromBytes(material.getBytes(UTF_8));
    }

    static String stamp(Path file)throws IOException {
        if(Files.isSymbolicLink(file)) {
            if(!Files.isRegularFile(file))return "-";
            Path target=file.toRealPath();
            return "link:"+target+"|"+stamp(target);
        }
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return "-";
        var attr=Files.readAttributes(file,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        return attr.fileKey()+"|"+attr.size()+"|"+attr.lastModifiedTime()+"|"+attr.creationTime();
    }

    static List<Path> inputs(Path dir,JsonObject report)throws IOException {
        var files=new ArrayList<Path>();
        for(String n:List.of("observations.json","scenario.json","acceptance.json","profile.json","installation.json",
                             "candidate.rsbp","branch.json","tick-usage.json","history-request.json","reservation.json","history.rsev",
                             "execution.json","snapshot-attempt.json"))
            files.add(dir.resolve(n));
        Path runs=dir.getParent();
        if(runs!=null && runs.isAbsolute() && runs.endsWith("out/runs"))
            files.add(runs.getParent().getParent().resolve("bundle.json"));
        if(report.has("snapshotAttempt")) {
            String previous=report.get("snapshotAttempt").isJsonObject()?
                str(report.getAsJsonObject("snapshotAttempt"),"runId",""):"";
            if(!previous.matches("run-[a-zA-Z0-9_-]+"))throw new IOException("RESTORE_ATTEMPT_MISMATCH 关联运行号无效");
            Path failed=dir.resolveSibling(previous);
            if(Files.isSymbolicLink(failed))throw new IOException("RESTORE_ATTEMPT_MISMATCH 关联目录已改变");
            for(String name:List.of("report.json","branch.json","observations.json","history.rsev","reservation.json"))
                files.add(failed.resolve(name));
        }
        Path bp=BlueprintIO.forEvidence(dir);
        if(!bp.equals(dir.resolve("candidate.rsbp")))files.add(bp);
        return files;
    }

    static String inputStamp(Path dir,JsonObject report)throws IOException {
        return inputStamp(dir,report,false);
    }

    private static String inputStamp(Path dir,JsonObject report,boolean publishing)throws IOException {
        var s=new StringBuilder(dir.toRealPath().toString()).append('\n');
        // The staging copy still exists while the index is built. Once published, any
        // surviving or reintroduced plain copy must trigger a fresh check of both originals.
        Path temporary=publishing && ObservationArchive.HISTORY.equals(str(report,"trace",""))
                ? dir.resolve(ObservationArchive.PLAIN):null;
        for(Path file:inputs(dir,report))s.append(file).append('=').append(file.equals(temporary)?"-":stamp(file)).append('\n');
        return s.toString();
    }

    static String binding(Path dir,JsonObject report)throws IOException {
        return binding(inputStamp(dir,report),report);
    }

    static String binding(String stamp,JsonObject report) {
        return id("record",stamp+Json.GSON.toJson(report));
    }

    static void create(Path dir,Blueprint bp,Scenario spec,JsonObject observed,JsonObject report,JsonObject facts)throws IOException {
        dir=dir.toRealPath();
        var derived=EvidenceData.build(bp,spec,observed,report,facts);
        derived.requirements=RequirementReview.freeze(bp,spec,report);
        var snapshot=derived.finish(dir,binding(inputStamp(dir,report,true),report),true);
        CACHE.put(dir,new SoftReference<>(snapshot));
    }

    static Open open(Path root,Path dir,JsonObject archived,String binding)throws IOException {
        dir=dir.toRealPath();
        var ref=CACHE.get(dir);
        Snapshot cached=ref==null?null:ref.get();
        if(dir.startsWith(root) && cached!=null && cached.binding.equals(binding) &&
                cached.indexStamp.equals(stamp(dir.resolve(INDEX))))
            return new Open(cached,true,0,0);
        Path selected=dir;
        var verified=new Snapshot[1];
        var inspected=new long[1];
        var args=obj("report",dir.resolve("report.json").toString());
        var result=Simulations.verify(args,(folder,bp,spec,observed,report,facts)->{
            if(!folder.toRealPath().equals(selected))throw new IOException("REFERENCE_MISMATCH 运行目录发生变化");
            requireFields(selected,archived,report,"test","planId","semanticRevision","checks","diagnostics",
                    "metrics","complete","uncovered","unexecuted","measurementOnly","sampleCoverage",
                    "transport","farmSamples","environment","assertions","obligations");
            var derived=EvidenceData.build(bp,spec,observed,report,facts);
            derived.requirements=RequirementReview.freeze(bp,spec,report);
            verified[0]=derived.finish(selected,binding,false);
            inspected[0]=derived.inspected;
        });
        if(verified[0]==null||yes(result,"historicalOnly",false))
            throw new IOException("HISTORICAL_ONLY 原语义或完整证据不可用");
        if(!binding.equals(binding(dir,Json.read(dir.resolve("report.json")))))
            throw new IOException("STALE_REFERENCE 复核期间归档发生变化");
        CACHE.put(dir,new SoftReference<>(verified[0]));
        return new Open(verified[0],false,Files.size(ObservationArchive.originalFile(dir)),inspected[0]);
    }

    /** Every evidence view compares the same sealed representation, including portable source redactions. */
    static void requireFields(Path member,JsonObject archived,JsonObject report,String... keys) throws IOException {
        for(String key:keys) {
            var stored=archived.get(key);
            var derived=report.get(key);
            if(Objects.equals(stored,derived))continue;
            if(derived!=null && Objects.equals(stored,JsonParser.parseString(Json.GSON.toJson(derived))))continue;
            if("obligations".equals(key) && ProjectArchive.matchesPortableOrigins(member,archived,report))continue;
            throw new IOException("EVIDENCE_MISMATCH 复判与原报告不同 "+key);
        }
    }

    static long read(Path dir,Snapshot snapshot,List<Row> rows,JsonArray records)throws IOException {
        if(!"INDEX".equals(snapshot.source)) {
            for(var row:rows)records.add(row.inline.deepCopy());
            return 0;
        }
        long bytes=0;
        Path file=dir.resolve(INDEX);
        try(var channel=FileChannel.open(file,StandardOpenOption.READ)) {
            for(var r:rows) {
                var buf=ByteBuffer.allocate(r.length);
                while(buf.hasRemaining()) {
                    int n=channel.read(buf,r.offset+buf.position());
                    if(n<0)throw new EOFException("STALE_REFERENCE 记录片段不完整");
                }
                if(checksum(buf.array())!=r.checksum) {
                    CACHE.remove(dir);
                    throw new IOException("STALE_INDEX 索引行已变化，请从原始观测重新取证");
                }
                bytes+=r.length;
                records.add(JsonParser.parseString(new String(buf.array(),UTF_8)));
            }
        }
        if(!snapshot.indexStamp.equals(stamp(file)))throw new IOException("STALE_REFERENCE 索引在查询期间发生变化");
        return bytes;
    }
}
