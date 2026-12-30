package dev.rsl.core;

import com.google.gson.*;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import dev.rsl.core.Blueprint.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;

/** Portable RSL blueprints. All coordinates are local to the named part. */
public final class BlueprintIO {
    private BlueprintIO() {}

    /** The evidence directory can belong to an archived run or sit beside a standalone .rsbp file. */
    public static Path forEvidence(Path directory) {
        var file=directory.resolve("candidate.rsbp");
        var name=directory.getFileName();
        if (!Files.isRegularFile(file) && name!=null && name.toString().endsWith(".rsbp.files"))
            return directory.resolveSibling(name.toString().substring(0,name.toString().length()-".files".length()));
        return file;
    }
    private static final Gson GSON = Json.GSON.newBuilder().serializeNulls().create();
    public static final int FORMAT = 2;

    /** Ranges restore the original list order without coupling the contents of different sections. */
    public record Range(int start, int count) {}
    public record Table(String file, List<Range> order) {}
    public record Compression(int paletteSize, int bitsPerIndex, int templates, int instances, int patches) {}
    public record Section(String partId, Pos section, String blocks, String origins, List<Range> cellOrder,
                          Compression compression, Table ports, Table entities, Table blockEntities,
                          Map<String,Table> traceTables) {}
    public record Manifest(int formatVersion, String compilerVersion, String semanticRevision, String candidateId,
                           String designId, String profileId, String name, List<Part> parts,
                           List<Section> sections, int cellCount, @JsonAdapter(MetadataJson.class) JsonObject metadata,
                           Integer portCount, Integer entityCount, Integer blockEntityCount,
                           Table unlocatedEntities, Table unlocatedBlockEntities, Map<String,Integer> traceCounts) {}
    public record SectionData(String part, Pos section, List<Cell> cells, List<Port> ports,
                              List<JsonObject> entities, List<JsonObject> blockEntities, JsonObject traceData) {}

    private record Key(String part, Pos section) {}
    private static final Key UNLOCATED = new Key(null, null);
    static final List<String> SPATIAL_TRACES = List.of("ports", "entities", "slots");

    /** Per-reader bounded cache for immutable values. Unique source spans
     * must not accumulate in a second index while a parent archive is open. */
    private static final class Shared<T> {
        private final Object[] entries=new Object[4096];
        @SuppressWarnings("unchecked")
        T value(T item) {
            int i=item.hashCode() & (entries.length-1);
            var previous=entries[i];
            if(item.equals(previous))return (T)previous;
            entries[i]=item;
            return item;
        }
    }

    private static final class ArchiveInput extends JsonReader {
        private final Shared<String> names,values;
        ArchiveInput(InputStream input,Shared<String> names,Shared<String> values) {
            super(new InputStreamReader(input,StandardCharsets.UTF_8));
            this.names=names;
            this.values=values;
        }
        @Override public String nextName() throws IOException { return names.value(super.nextName()); }
        @Override public String nextString() throws IOException { return values.value(super.nextString()); }
    }

    /** Preserve the mutable metadata tree. Only identical primitive tokens
     * share storage, so JSON numbers such as 1, 1.0 and 1e0 remain distinct. */
    private static final class MetadataJson extends TypeAdapter<JsonObject> {
        private static final TypeAdapter<JsonElement> ELEMENT=Json.GSON.getAdapter(JsonElement.class);

        @Override public void write(JsonWriter output,JsonObject metadata) throws IOException {
            ELEMENT.write(output,metadata);
        }
        @Override public JsonObject read(JsonReader input) throws IOException {
            if(!(input instanceof ArchiveInput))return ELEMENT.read(input).getAsJsonObject();
            return new Tree().read(input).getAsJsonObject();
        }

        private static final class Tree {
            private final Shared<JsonElement> strings=new Shared<>();
            private final JsonElement[] numbers=new JsonElement[4096];
            JsonElement read(JsonReader in) throws IOException {
                return switch(in.peek()) {
                    case BEGIN_OBJECT -> {
                        var row=new JsonObject();
                        in.beginObject();
                        while(in.hasNext())row.add(in.nextName(),read(in));
                        in.endObject();
                        yield row;
                    }
                    case BEGIN_ARRAY -> {
                        var rows=new JsonArray();
                        in.beginArray();
                        while(in.hasNext())rows.add(read(in));
                        in.endArray();
                        yield rows;
                    }
                    case STRING -> strings.value(ELEMENT.read(in));
                    case NUMBER -> {
                        var value=ELEMENT.read(in);
                        var text=value.getAsString();
                        int slot=text.hashCode() & (numbers.length-1);
                        var cached=numbers[slot];
                        if(cached!=null && cached.getAsString().equals(text))yield cached;
                        numbers[slot]=value;
                        yield value;
                    }
                    default -> ELEMENT.read(in);
                };
            }
        }
    }

    public static Pos sectionOf(Pos position) { return ArchiveSection.section(position); }

    static String partOf(JsonObject object) {
        return object.has("part") ? object.get("part").getAsString() : Blueprint.MAIN;
    }

    private static int floor(JsonElement value) {
        return (int) Math.floor(value.getAsDouble());
    }

    // A free entity belongs to the section containing its anchor, even if its box spans a seam.
    private static Key location(JsonObject object) {
        var pos = object.get("pos");
        if (pos == null || pos.isJsonNull()) return UNLOCATED;
        Pos anchor;
        if (pos.isJsonArray()) {
            var a = pos.getAsJsonArray();
            anchor = new Pos(floor(a.get(0)), floor(a.get(1)), floor(a.get(2)));
        } else {
            var p = pos.getAsJsonObject();
            anchor = new Pos(floor(p.get("x")), floor(p.get("y")), floor(p.get("z")));
        }
        return new Key(partOf(object), sectionOf(anchor));
    }

    private static final class Rows<T> {
        final List<T> values = new ArrayList<>();
        final List<Range> order = new ArrayList<>();

        void add(int ordinal, T value) {
            values.add(value);
            if (!order.isEmpty()) {
                Range tail = order.getLast();
                if (tail.start() + tail.count() == ordinal) {
                    order.set(order.size() - 1, new Range(tail.start(), tail.count() + 1));
                    return;
                }
            }
            order.add(new Range(ordinal, 1));
        }

        Table reference(String file) { return order.isEmpty() ? null : new Table(file, order); }
    }

    private static final class Group {
        final Rows<Cell> cells = new Rows<>();
        Section retained;
        final Rows<Port> ports = new Rows<>();
        final Rows<JsonObject> entities = new Rows<>(), tiles = new Rows<>();
        final Map<String,Rows<JsonObject>> traces = new LinkedHashMap<>();
    }

    private static JsonObject copy(JsonObject source) {
        var result = new JsonObject();
        source.entrySet().forEach(e -> result.add(e.getKey(), e.getValue()));
        return result;
    }

    /** Keep the spatial part of provenance with the physical data. Do not mutate the caller's metadata. */
    private static JsonObject splitTraces(JsonObject metadata, Set<String> parts, Map<Key,Group> groups,
                                          Map<String,Integer> counts) {
        if (!metadata.has("traceData") || !metadata.get("traceData").isJsonObject()) return metadata;
        var global = copy(metadata.getAsJsonObject("traceData"));
        for (String key : SPATIAL_TRACES) {
            if (!global.has(key) || !global.get(key).isJsonArray()) continue;
            var rows = global.getAsJsonArray(key);
            var locations = new ArrayList<Key>();
            for (var item : rows) {
                if (!item.isJsonObject()) break;
                var location = location(item.getAsJsonObject());
                if (!parts.contains(location.part())) break;
                locations.add(location);
            }
            // Preserve opaque legacy tables intact if they cannot be assigned to a section.
            if (locations.size() != rows.size()) continue;
            for (int i = 0; i < rows.size(); i++) {
                var group = groups.computeIfAbsent(locations.get(i), k -> new Group());
                group.traces.computeIfAbsent(key, k -> new Rows<>()).add(i, rows.get(i).getAsJsonObject());
            }
            counts.put(key, rows.size());
            global.remove(key);
        }
        var result = copy(metadata);
        result.add("traceData", global);
        return result;
    }

    private static void groupTables(Map<Key,Group> groups, List<Port> ports,
                                    List<JsonObject> entities, List<JsonObject> tiles) {
        for (int i = 0; i < ports.size(); i++) {
            Port p = ports.get(i);
            groups.computeIfAbsent(new Key(p.part(), sectionOf(p.pos())), k -> new Group()).ports.add(i, p);
        }
        for (int i = 0; i < entities.size(); i++) {
            var e = entities.get(i);
            groups.computeIfAbsent(location(e), k -> new Group()).entities.add(i, e);
        }
        for (int i = 0; i < tiles.size(); i++) {
            var e = tiles.get(i);
            groups.computeIfAbsent(location(e), k -> new Group()).tiles.add(i, e);
        }
    }

    public static void write(Path path, Blueprint bp) throws IOException {
        write(path, bp, null);
    }

    /** The validated cells and section order belong to a single read of the parent. */
    public record Parent(Path path, Blueprint blueprint, List<Section> sections) {}

    public static Parent readParent(Path path,String revision) throws IOException {
        try(var reader=open(path)) {
            var manifest=reader.header;
            if(!revision.equals(manifest.semanticRevision()))
                throw new IllegalArgumentException("SEMANTIC_REVISION 增量候选与工程的语义修订不一致，请另建候选");
            return new Parent(path,reader.read(),manifest.formatVersion()==FORMAT &&
                    Semantics.COMPILER.equals(manifest.compilerVersion())?manifest.sections():List.of());
        }
    }

    /** Start a distinct candidate from an existing archive. ZipFS copies untouched compressed entries. */
    public static void write(Path path, Blueprint bp, Path previous) throws IOException {
        write(path,bp,previous,null);
    }

    public static int writeDerived(Path path, Blueprint bp, Parent prior) throws IOException {
        return write(path,bp,prior==null?null:prior.path(),prior);
    }

    private static int write(Path path, Blueprint bp, Path previous, Parent prior) throws IOException {
        if (previous != null && Files.exists(path) && Files.isSameFile(path, previous))
            throw new IOException("增量输出须另存新候选 " + path);
        Path parent = Files.createDirectories(path.toAbsolutePath().getParent());
        Path temp = Files.createTempDirectory(parent, ".rsbp-");
        Path output = temp.resolve("candidate.rsbp");
        int retained;
        try {
            if (previous != null) Files.copy(previous, output);
            try (var fs = FileSystems.newFileSystem(output, Map.of("create", "true", "forceZIP64End", "true"))) {
                retained=new Writer(fs.getPath("/")).store(bp,prior);
            }
            Files.move(output, path, StandardCopyOption.REPLACE_EXISTING);
            return retained;
        } finally {
            Files.deleteIfExists(output);
            Files.deleteIfExists(temp);
        }
    }

    private static final class Writer {
        private final Path root;
        private final Set<Path> obsolete = new HashSet<>();
        private final Map<ByteBuffer,String> templates = new HashMap<>();
        private final Set<String> names = new HashSet<>();

        Writer(Path root) throws IOException {
            this.root = root;
            for (String dir : List.of("blocks", "origins", "ports", "entities", "block_entities", "traces")) {
                try (var files = Files.list(Files.createDirectories(root.resolve(dir)))) {
                    files.forEach(obsolete::add);
                }
            }
            // Retire the three global v1 tables when upgrading a previous candidate.
            for (String old : List.of("ports.json", "entities.json", "block_entities.json"))
                Files.deleteIfExists(root.resolve(old));
        }

        private String replaceChanged(String name, byte[] bytes) throws IOException {
            Path file = root.resolve(name);
            obsolete.remove(file);
            if (Files.notExists(file) || !Arrays.equals(bytes, Files.readAllBytes(file))) Files.write(file, bytes);
            return name;
        }

        private String json(String name, Object value) throws IOException {
            var file=root.resolve(name);
            if(Files.notExists(file) || value instanceof Manifest) {
                obsolete.remove(file);
                try(var out=new BufferedWriter(new OutputStreamWriter(Files.newOutputStream(file),StandardCharsets.UTF_8),65536)) {
                    GSON.toJson(value,out);
                }
                return name;
            }
            return replaceChanged(name,GSON.toJson(value).getBytes(StandardCharsets.UTF_8));
        }

        private Table table(String dir, String id, Rows<?> rows) throws IOException {
            if (rows.values.isEmpty()) return null;
            return rows.reference(json(dir + "/" + id + ".json", rows.values));
        }

        private String template(byte[] bytes) throws IOException {
            // Share encoded material data only. Parts, instances, owners and sources remain distinct.
            var content = ByteBuffer.wrap(bytes);
            String known = templates.get(content);
            if (known != null) return known;
            String base = "blocks/" + Integer.toUnsignedString(content.hashCode(), 16);
            String name = base + ".bin";
            for (int n = 1; !names.add(name); n++) name = base + "-" + n + ".bin";
            templates.put(content, name);
            return replaceChanged(name, bytes);
        }

        private boolean sameCells(Section section,List<Cell> old,List<Cell> current) {
            int n=0;
            for(var range:section.cellOrder())for(int j=0;j<range.count();j++) {
                if(n==current.size() || !current.get(n++).equals(old.get(range.start()+j)))return false;
            }
            return n==current.size();
        }

        // Reserve all surviving block names before encoding any new section.
        // A changed section can have the same hash as a different retained one.
        private int retain(Parent prior,Map<Key,Group> groups,Map<String,Integer> parts) throws IOException {
            int count=0;
            for(var section:prior.sections()) {
                if(section.blocks()==null || section.origins()==null || section.compression()==null)continue;
                var group=groups.get(new Key(section.partId(),section.section()));
                if(group==null || group.cells.values.isEmpty())continue;
                var id=parts.get(section.partId())+"_"+section.section().key();
                if(!section.origins().equals("origins/"+id+".json") ||
                        !sameCells(section,prior.blueprint().cells(),group.cells.values))continue;
                if(names.add(section.blocks())) {
                    var file=root.resolve(section.blocks());
                    templates.put(ByteBuffer.wrap(Files.readAllBytes(file)),section.blocks());
                    obsolete.remove(file);
                }
                obsolete.remove(root.resolve(section.origins()));
                group.retained=section;
                count++;
            }
            return count;
        }

        int store(Blueprint bp,Parent prior) throws IOException {
            var groups = new LinkedHashMap<Key,Group>();
            for (int i = 0; i < bp.cells().size(); i++) {
                var c = bp.cells().get(i);
                groups.computeIfAbsent(new Key(c.part(), sectionOf(c.pos())), k -> new Group()).cells.add(i, c);
            }
            groupTables(groups, bp.ports(), bp.entities(), bp.blockEntities());
            var parts = new HashMap<String,Integer>();
            for (int i = 0; i < bp.parts().size(); i++) parts.put(bp.parts().get(i).id(), i);
            var sections = new ArrayList<Section>();
            Group extra = groups.remove(UNLOCATED);
            var traceCounts = new LinkedHashMap<String,Integer>();
            var metadata = splitTraces(bp.metadata(), parts.keySet(), groups, traceCounts);
            int retained=prior==null?0:retain(prior,groups,parts);
            for (var entry : groups.entrySet()) {
                Key key = entry.getKey();
                Group group = entry.getValue();
                Integer part = parts.get(key.part());
                if (part == null) throw new IOException("Unknown blueprint part " + key.part());
                String id = part + "_" + key.section().key();
                String blocks = null, origins = null;
                Compression compression = null;
                if(group.retained!=null) {
                    blocks=group.retained.blocks();
                    origins=group.retained.origins();
                    compression=group.retained.compression();
                } else if (!group.cells.values.isEmpty()) {
                    var section = new ArchiveSection();
                    for (var cell : group.cells.values) section.add(cell);
                    var encoding = section.encode();
                    blocks = template(encoding.bytes());
                    origins = json("origins/" + id + ".json", section.origins());
                    compression = encoding.statistics();
                }
                var traces = new LinkedHashMap<String,Table>();
                for (var t : group.traces.entrySet())
                    traces.put(t.getKey(), table("traces", id + "-" + t.getKey(), t.getValue()));
                sections.add(new Section(key.part(), key.section(), blocks, origins, group.cells.order, compression,
                        table("ports", id, group.ports), table("entities", id, group.entities),
                        table("block_entities", id, group.tiles), traces));
            }
            var manifest = new Manifest(FORMAT, Semantics.COMPILER, Semantics.revision(bp.metadata()),
                    bp.candidateId(), bp.designId(), bp.profileId(), bp.name(), bp.parts(), sections,
                    bp.cells().size(), metadata, bp.ports().size(), bp.entities().size(), bp.blockEntities().size(),
                    extra == null ? null : table("entities", "unlocated", extra.entities),
                    extra == null ? null : table("block_entities", "unlocated", extra.tiles), traceCounts);
            for (Path stale : obsolete) Files.delete(stale);
            json("manifest.json", manifest);
            return retained;
        }
    }

    /** Keep one ZIP directory and one section index open across projection and query requests. */
    public static Reader open(Path path) throws IOException {
        var zip = new ZipFile(path.toFile());
        try {
            return new Reader(zip);
        } catch (IOException | RuntimeException e) {
            zip.close();
            if (e instanceof IOException io) throw io;
            throw new IOException("Invalid blueprint " + path, e);
        }
    }

    public static Blueprint read(Path path) throws IOException {
        try (var archive = open(path)) { return archive.read(); }
    }

    /** Read only manifest.json. Absent v1 table counts remain unknown until Reader.manifest() indexes them. */
    public static Manifest readManifest(Path path) throws IOException {
        try (var archive = open(path)) { return archive.header; }
    }

    /** Backwards-compatible cells-only access. The coordinates are signed section indices. */
    public static List<Cell> readSection(Path path, String partId, Pos section) throws IOException {
        try (var archive = open(path)) {
            Section entry = archive.index.get(new Key(partId, section));
            if (entry == null) return List.of();
            var cells = new OrderedCells();
            archive.cells(entry, cells);
            return cells.values();
        }
    }

    public static SectionData readSectionData(Path path, String partId, Pos section) throws IOException {
        try (var archive = open(path)) { return archive.readSection(partId, section); }
    }

    /** Full reads know the final size. A section-only read has sparse global
     * ordinals and must not allocate storage proportional to the entire machine. */
    private static final class OrderedCells {
        private final TreeMap<Integer,Cell> sparse;
        private final Cell[] dense;
        private int count;
        OrderedCells() { sparse=new TreeMap<>(); dense=null; }
        OrderedCells(int size,int sections) throws IOException {
            if(size<0 || size>4096L*sections)throw new IOException("Inconsistent blueprint cell count "+size);
            dense=new Cell[size]; sparse=null;
        }
        void put(int i,Cell cell) {
            if(dense==null) {
                if(sparse.put(i,cell)==null)count++;
            } else {
                if(dense[i]==null)count++;
                dense[i]=cell;
            }
        }
        List<Cell> values() throws IOException {
            if(dense==null)return List.copyOf(sparse.values());
            if(count!=dense.length)throw new IOException("Inconsistent blueprint ordinals for cells");
            return List.of(dense);
        }
    }

    public static final class Reader implements Closeable {
        private final ZipFile zip;
        private final Shared<String> names=new Shared<>(),strings=new Shared<>();
        private final Shared<List<String>> chains=new Shared<>();
        private final Shared<Map<String,String>> properties=new Shared<>();
        private final Shared<Map<String,Source>> sources=new Shared<>();
        private final Map<Key,Section> index = new LinkedHashMap<>();
        private Manifest header;
        private List<Port> oldPorts;
        private List<JsonObject> oldEntities, oldTiles;

        private Reader(ZipFile zip) throws IOException {
            this.zip = zip;
            header = json("manifest.json", Manifest.class);
            if (header.formatVersion() != 1 && header.formatVersion() != FORMAT)
                throw new IOException("Unsupported .rsbp format version " + header.formatVersion());
            if (header.semanticRevision() != null && !header.semanticRevision().equals(Semantics.revision(header.metadata())))
                throw new IOException("蓝图清单与元数据的 semanticRevision 不一致");
            for (var s : header.sections()) {
                var key = new Key(s.partId(), s.section());
                if (index.put(key, s) != null) throw new IOException("Duplicate blueprint section " + key);
            }
        }

        @Override public void close() throws IOException { zip.close(); }

        /** A v1 archive has no spatial table index. Build it once, including entity-only sections. */
        public Manifest manifest() throws IOException {
            if (header.formatVersion() == 1 && oldPorts == null) {
                oldPorts = Arrays.asList(json("ports.json", Port[].class));
                oldEntities = Arrays.asList(json("entities.json", JsonObject[].class));
                oldTiles = Arrays.asList(json("block_entities.json", JsonObject[].class));
                var groups = new LinkedHashMap<Key,Group>();
                groupTables(groups, oldPorts, oldEntities, oldTiles);
                Group extra = groups.remove(UNLOCATED);
                groups.forEach((k, g) -> {
                    var prior = index.get(k);
                    index.put(k, new Section(k.part(), k.section(), prior == null ? null : prior.blocks(),
                            prior == null ? null : prior.origins(), null, null, g.ports.reference("ports.json"),
                            g.entities.reference("entities.json"), g.tiles.reference("block_entities.json"), Map.of()));
                });
                header = new Manifest(1, header.compilerVersion(), header.semanticRevision(), header.candidateId(),
                        header.designId(), header.profileId(), header.name(), header.parts(), List.copyOf(index.values()),
                        header.cellCount(), header.metadata(), oldPorts.size(), oldEntities.size(), oldTiles.size(),
                        extra == null ? null : extra.entities.reference("entities.json"),
                        extra == null ? null : extra.tiles.reference("block_entities.json"), Map.of());
            }
            return header;
        }

        public Blueprint read() throws IOException {
            Manifest m = manifest();
            var data = contents(null, null, m.sections());
            var metadata = copy(m.metadata());
            if (!data.traceData().isEmpty()) {
                var all = copy(metadata.getAsJsonObject("traceData"));
                data.traceData().entrySet().forEach(e -> all.add(e.getKey(), e.getValue()));
                metadata.add("traceData", all);
            }
            return new Blueprint(m.candidateId(), m.designId(), m.profileId(), m.name(), m.parts(),
                    data.cells(), data.ports(), data.entities(), data.blockEntities(), metadata);
        }

        public SectionData readSection(String partId, Pos section) throws IOException {
            manifest();
            var entry = index.get(new Key(partId, section));
            return contents(partId, section, entry == null ? List.of() : List.of(entry));
        }

        private SectionData contents(String partId, Pos section, List<Section> selected) throws IOException {
            var cells=section==null?new OrderedCells(header.cellCount(),selected.size()):new OrderedCells();
            var ports = new TreeMap<Integer,Port>();
            var entities = new TreeMap<Integer,JsonObject>();
            var tiles = new TreeMap<Integer,JsonObject>();
            var traces = new LinkedHashMap<String,TreeMap<Integer,JsonObject>>();
            if (header.traceCounts() != null) header.traceCounts().keySet().forEach(k -> traces.put(k, new TreeMap<>()));
            for (var s : selected) {
                cells(s, cells);
                table(s.ports(), oldPorts, Port[].class, ports);
                table(s.entities(), oldEntities, JsonObject[].class, entities);
                table(s.blockEntities(), oldTiles, JsonObject[].class, tiles);
                if (s.traceTables() != null) for (var t : s.traceTables().entrySet())
                    table(t.getValue(), null, JsonObject[].class, traces.get(t.getKey()));
            }
            if (section == null) {
                table(header.unlocatedEntities(), oldEntities, JsonObject[].class, entities);
                table(header.unlocatedBlockEntities(), oldTiles, JsonObject[].class, tiles);
                checkCount("ports", ports, header.portCount());
                checkCount("entities", entities, header.entityCount());
                checkCount("blockEntities", tiles, header.blockEntityCount());
                for (var t : traces.entrySet()) checkCount(t.getKey(), t.getValue(), header.traceCounts().get(t.getKey()));
            }
            var sources = new JsonObject();
            traces.forEach((name, rows) -> {
                var array = new JsonArray();
                rows.values().forEach(array::add);
                sources.add(name, array);
            });
            return new SectionData(partId, section, cells.values(), List.copyOf(ports.values()),
                    List.copyOf(entities.values()), List.copyOf(tiles.values()), sources);
        }

        private static void checkCount(String name, TreeMap<Integer,?> rows, int expected) throws IOException {
            if (rows.size() != expected || (!rows.isEmpty() && (rows.firstKey() != 0 || rows.lastKey() != expected - 1)))
                throw new IOException("Inconsistent blueprint ordinals for " + name);
        }

        private <T> void table(Table ref, List<T> legacy, Class<T[]> type, Map<Integer,T> result) throws IOException {
            if (ref == null) return;
            var rows = legacy != null ? legacy : Arrays.asList(json(ref.file(), type));
            int n = 0;
            for (var range : ref.order()) for (int j = 0; j < range.count(); j++) {
                int ordinal = range.start() + j;
                int i = legacy == null ? n++ : ordinal;
                if (i >= rows.size() || result.put(ordinal, rows.get(i)) != null)
                    throw new IOException("Invalid blueprint table index " + ref.file());
            }
            if (legacy == null && n != rows.size()) throw new IOException("Table size mismatch " + ref.file());
        }

        private void cells(Section s, OrderedCells output) throws IOException {
            if (s.blocks() == null && s.origins() == null) return;
            try (InputStream input = entry(s.blocks())) {
                var origins = json(s.origins(), ArchiveSection.Origins.class);
                origins.dictionary().replaceAll(source->{
                    var chain=chains.value(source.chain());
                    return chain==source.chain()?source:new Source(source.file(),source.line(),source.column(),
                            source.start(),source.end(),source.path(),source.reason(),chain);
                });
                int[] order = new int[origins.cells().size()];
                if (header.formatVersion() == FORMAT) {
                    int i = 0;
                    for (var span : s.cellOrder()) for (int j = 0; j < span.count(); j++)
                        order[i++] = span.start() + j;
                    if (i != order.length) throw new IOException("Cell order mismatch " + s.origins());
                }
                int before=output.count;
                ArchiveSection.restore(s.partId(),s.section(),ArchiveSection.decode(input),origins,(i,cell)->{
                    var state=properties.value(cell.state());
                    var refs=sources.value(cell.sources());
                    if(state!=cell.state() || refs!=cell.sources())
                        cell=new Cell(cell.part(),cell.pos(),cell.block(),state,cell.owner(),refs);
                    output.put(header.formatVersion()==1?i:order[i],cell);
                });
                if(output.count-before!=order.length)throw new IOException("Repeated cell ordinal "+s.origins());
            } catch (IndexOutOfBoundsException | NullPointerException e) {
                throw new IOException("Invalid blueprint section " + s.partId() + "/" + s.section().key(), e);
            }
        }

        private InputStream entry(String name) throws IOException {
            var e = zip.getEntry(name);
            if (e == null) throw new IOException("Missing blueprint entry " + name);
            return zip.getInputStream(e);
        }

        private <T> T json(String name, Class<T> type) throws IOException {
            try(var reader=new ArchiveInput(entry(name),names,strings)) {
                T value=GSON.fromJson(reader,type);
                if(reader.peek()!=JsonToken.END_DOCUMENT)throw new IOException("Trailing blueprint data "+name);
                return value;
            } catch (JsonParseException e) {
                throw new IOException("Invalid blueprint entry " + name, e);
            }
        }
    }
}
