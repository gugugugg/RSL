package dev.rsl.farm;

import java.util.ArrayList;
import java.util.List;

/** Conservation bounds for a set of indistinguishable items and a terminal output container. */
public final class BatchLedger {
    public record Range(int minimum, int maximum) {
        public String equalTo(int required) {
            if (required < minimum || required > maximum) return "FAIL";
            return minimum == maximum ? "PASS" : "INCONCLUSIVE";
        }
    }

    public record Receipt(String source, int bornGt, int deadlineGt, int count, Range firstDelivery,
                          String status) {}

    private static final class Batch {
        final String source;
        final int born, deadline, count, earlierDeliveries;
        int lower, upper;
        Batch(String source, int born, int deadline, int count, int earlierDeliveries) {
            this.source = source;
            this.born = born;
            this.deadline = deadline;
            this.count = count;
            this.earlierDeliveries = earlierDeliveries;
        }
    }

    private final List<Batch> batches = new ArrayList<>();
    private final int old;
    private int generated, delivered, gt = -1;

    public BatchLedger(int old) { this.old = old; }

    public void issue(String source, int bornGt, int deadlineGt, int count) {
        if (count <= 0 || bornGt <= gt || deadlineGt < bornGt) throw new IllegalArgumentException("Bad batch " + source);
        batches.add(new Batch(source,bornGt,deadlineGt,count,delivered));
        generated += count;
    }

    public void observe(int tick, int totalDelivered) {
        if (tick <= gt || totalDelivered < delivered || totalDelivered > old + generated)
            throw new IllegalArgumentException("Non-terminal output or missing source evidence at " + tick);
        gt = tick;
        delivered = totalDelivered;
        for (var batch : batches) {
            if (tick > batch.deadline || tick < batch.born) continue;
            // Every non-target item can explain at most one receipt. Respect the time of first availability.
            int other = old + generated - batch.count;
            batch.lower = Math.max(batch.lower, delivered - other);
            batch.upper = Math.min(batch.count, delivered - batch.earlierDeliveries);
        }
    }

    public List<Receipt> receipts() {
        var result = new ArrayList<Receipt>();
        for (var batch : batches) {
            var bounds = new Range(batch.lower,batch.upper);
            String status = gt < batch.deadline && batch.lower < batch.count ? "INCONCLUSIVE" : bounds.equalTo(batch.count);
            result.add(new Receipt(batch.source,batch.born,batch.deadline,batch.count,bounds,status));
        }
        return result;
    }

    public Range newDeliveries() {
        return new Range(Math.max(0, delivered - old), Math.min(generated, delivered));
    }
}
