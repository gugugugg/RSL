package dev.rsl.build;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static java.nio.file.StandardOpenOption.*;

/** World-local journal. A forced intent must become durable before any game state changes. */
public final class BuildLedger {
    public enum Decision { SKIP, RETRY, RECONCILE }
    public record Intent(String placementId, int planRevision, int step, String actor, String mode,
                         String action, String location, JsonObject before, JsonObject expected,
                         JsonObject inventory, JsonObject expectedInventory) {}
    public record Entry(long sequence, String deploymentId, String candidateId, Intent intent, JsonObject actual, JsonObject inventory,
                        Decision decision, String note) {}

    private final Path folder;
    private final String deploymentId, candidateId;
    private final Map<Integer,Entry> completed = new LinkedHashMap<>();
    private long sequence;
    private Entry pending;

    public BuildLedger(Path folder) throws IOException {
        this(folder,null,null);
    }

    public BuildLedger(Path folder,String deploymentId,String candidateId) throws IOException {
        this.folder = folder;
        this.deploymentId=deploymentId;
        this.candidateId=candidateId;
        if (Files.notExists(folder)) return;
        try (var files = Files.list(folder)) {
            for (Path file : files.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().toList()) {
                var entry = Json.read(file, Entry.class);
                if (deploymentId!=null && (!deploymentId.equals(entry.intent.placementId) ||
                        entry.deploymentId!=null && !deploymentId.equals(entry.deploymentId)) ||
                        candidateId!=null && entry.candidateId!=null && !candidateId.equals(entry.candidateId))
                    throw new IOException("Build journal belongs to another deployment or candidate at "+file);
                if (entry.sequence != ++sequence) throw new IOException("Non-contiguous build journal at " + file);
                if (pending != null) throw new IOException("Unsettled build operation before " + file);
                accept(entry);
            }
        }
    }

    public static Decision recover(Intent i, JsonObject site, JsonObject stock) {
        if (i.expected.equals(site) && i.expectedInventory.equals(stock)) return Decision.SKIP;
        if (i.before.equals(site) && i.inventory.equals(stock)) return Decision.RETRY;
        return Decision.RECONCILE;
    }

    public Entry pending() { return pending; }
    public static Entry last(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) return null;
        try (var records=Files.list(folder)) {
            var last=records.filter(f->f.getFileName().toString().matches("[0-9]{16}\\.json")).max(Comparator.naturalOrder());
            return last.isEmpty()?null:Json.read(last.get(),Entry.class);
        }
    }
    public Map<Integer,Entry> completed() { return Collections.unmodifiableMap(completed); }

    public void begin(Intent intent) throws IOException {
        if (pending != null) throw new IllegalStateException("Outstanding operation " + pending.sequence);
        if (deploymentId!=null && !deploymentId.equals(intent.placementId))
            throw new IllegalArgumentException("Build intent belongs to another deployment");
        long number = sequence + 1;
        var entry = new Entry(number, intent.placementId, candidateId, intent, null, null, null, "PENDING");
        write(file(number), entry);
        sequence = number;
        pending = entry;
    }

    public void finish(JsonObject actual, JsonObject stock, Decision decision, String note) throws IOException {
        var entry = new Entry(pending.sequence, pending.deploymentId, pending.candidateId, pending.intent, actual, stock, decision, note);
        write(file(sequence), entry);
        accept(entry);
    }

    private void accept(Entry entry) {
        pending = entry.decision == null || entry.decision == Decision.RECONCILE ? entry : null;
        if (entry.decision == Decision.SKIP) {
            if (entry.intent.action.equals("UNDO")) completed.remove(entry.intent.step);
            else completed.put(entry.intent.step, entry);
        }
    }

    private Path file(long number) { return folder.resolve("%016d.json".formatted(number)); }

    /** Replace only after the whole record, including its intent, has reached the storage device. */
    public static void write(Path path, Object value) throws IOException {
        Path temp = Files.createTempFile(Files.createDirectories(path.getParent()), ".record-", ".tmp");
        try {
            try (var channel = FileChannel.open(temp, WRITE)) {
                var bytes = ByteBuffer.wrap(Json.GSON.toJson(value).getBytes(StandardCharsets.UTF_8));
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
