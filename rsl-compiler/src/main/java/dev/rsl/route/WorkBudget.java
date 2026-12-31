package dev.rsl.route;

import java.util.*;
import java.util.function.Consumer;

/** Frozen task limits. Optional ceilings of zero are unspecified. */
public final class WorkBudget {
    public static final long DEFAULT_WORK = 5_000_000;
    public static final String METERING_VERSION = "rsl-work-1.2.1";
    public enum Kind { PREPARATION, REGION, PLACEMENT, EXPANSION, WIDEN, BACKTRACK, RIPUP, ROUTING, PHYSICAL,
        RECOMPUTE, VERIFY, REPAIR, SIMULATION, CANDIDATE, ITERATION }
    public record Limits(long work, long deadlineEpochMs, long expansions, long candidates,
                         long iterations, long simulationTicks) {
        public Limits(long work) { this(work, 0, 0, 0, 0, 0); }
        public Limits {
            if (work<0 || deadlineEpochMs<0 || expansions<0 || candidates<0 || iterations<0 ||
                    simulationTicks<0) throw new IllegalArgumentException("Negative budget limit");
        }
        public long ceiling(Kind kind) {
            return switch (kind) {
                case EXPANSION -> expansions;
                case CANDIDATE -> candidates;
                case ITERATION -> iterations;
                case SIMULATION -> simulationTicks;
                default -> 0;
            };
        }
    }

    public record Allocation(String id, Kind kind, long amount, String action,
                             String runId, Integer trialIndex, Integer attempt) {
        public Allocation(String id, Kind kind, long amount, String action) {
            this(id,kind,amount,action,null,null,null);
        }
    }
    public record Progress(Limits limits, long used, Map<Kind,Long> counts, String action, boolean cancelled,
                           long allocated, long remaining, Map<String,Allocation> reservations, String meteringVersion) {
        public Progress {
            // Older blueprints did not persist reservations or a derived balance.
            reservations = reservations == null ? Map.of() : Map.copyOf(reservations);
            counts = Map.copyOf(counts);
            allocated = 0;
            for (var hold:reservations.values()) allocated = Math.addExact(allocated, cost(hold.kind(),hold.amount()));
            remaining = limits.work() - used - allocated;
            if (used<0 || used>limits.work() || remaining<0) throw new IllegalArgumentException("Invalid work amount");
            if (meteringVersion==null) meteringVersion=METERING_VERSION;
        }
        public Progress(Limits limits, long used, Map<Kind,Long> counts, String action, boolean cancelled) {
            this(limits,used,counts,action,cancelled,0,0,Map.of(),METERING_VERSION);
        }
    }
    public record Change(String event, Allocation allocation, long actual, Progress progress) {}
    public static final class Stop extends RuntimeException {
        private final boolean cancelled;
        public Stop(String message, boolean cancelled) { super(message); this.cancelled = cancelled; }
        public boolean cancelled() { return cancelled; }
    }

    private static final ThreadLocal<WorkBudget> ACTIVE = new ThreadLocal<>();
    public static WorkBudget current() { return ACTIVE.get(); }
    @FunctionalInterface public interface Scope extends AutoCloseable { @Override void close(); }
    public Scope bind() {
        WorkBudget previous = current();
        if (previous!=null && previous.account!=account) throw new IllegalStateException("Cannot replace the active root budget");
        ACTIVE.set(this);
        return () -> { if (previous==null) ACTIVE.remove(); else ACTIVE.set(previous); };
    }
    /** Rebuilding an existing candidate or checking an overlay still pays for all actual work. */
    public Scope verification() {
        synchronized (account) { account.verificationDepth++; }
        return () -> { synchronized (account) { account.verificationDepth--; } };
    }

    private static final class Account {
        final Limits limits;
        final EnumMap<Kind,Long> counts = new EnumMap<>(Kind.class);
        final EnumMap<Kind,Long> pending = new EnumMap<>(Kind.class);
        final Map<String,Allocation> reservations = new LinkedHashMap<>();
        final Map<String,Long> settled = new HashMap<>();
        long used, allocated, lastPublished;
        private long statusInterval=1024;
        private boolean sampling;
        private long lastSignal, nextProbe;
        int verificationDepth;
        volatile boolean cancelled;
        String action = "ready";
        Consumer<Progress> listener;
        Consumer<Change> journal;
        Runnable control;
        Account(Progress state) {
            if (!METERING_VERSION.equals(state.meteringVersion()))
                throw new IllegalArgumentException("Unsupported metering version " + state.meteringVersion());
            limits=state.limits();
            restore(state);
        }
        void restore(Progress state) {
            used=lastPublished=state.used();
            counts.clear();
            counts.putAll(state.counts());
            cancelled|=state.cancelled();
            action=state.action();
            allocated=state.allocated();
            reservations.clear();
            reservations.putAll(state.reservations());
            settled.clear();
            pending.clear();
            for (var hold:reservations.values()) pending.merge(hold.kind(),hold.amount(),Math::addExact);
        }
    }
    private final Account account;

    public WorkBudget() { this(DEFAULT_WORK); }
    public WorkBudget(long limit) { this(limit, 0); }
    public WorkBudget(long limit, long alreadyUsed) { this(new Limits(limit), alreadyUsed); }
    public WorkBudget(Limits limits) { this(limits, 0); }
    private WorkBudget(Limits limits, long used) { this(new Progress(limits,used,Map.of(),"ready",false)); }
    public WorkBudget(Progress state) {
        var root=current();
        account=root==null ? new Account(state) : root.account;
    }
    public long limit() { return account.limits.work(); }
    public long used() { synchronized (account) { return account.used; } }
    public long allocated() { synchronized (account) { return account.allocated; } }
    public long remaining() { synchronized (account) { return limit()-account.used-account.allocated; } }
    public long count(Kind kind) { synchronized (account) { return account.counts.getOrDefault(kind,0L); } }
    public long remaining(Kind kind) {
        synchronized (account) {
            long ceiling=account.limits.ceiling(kind);
            long available=ceiling==0 ? Long.MAX_VALUE : ceiling-count(kind)-account.pending.getOrDefault(kind,0L);
            return cost(kind,1)==0 ? available : Math.min(available,remaining());
        }
    }
    public boolean expired() {
        long deadline=account.limits.deadlineEpochMs();
        return deadline!=0 && System.currentTimeMillis()>=deadline;
    }
    public boolean cancelled() { return account.cancelled || Thread.currentThread().isInterrupted(); }
    public void cancel() { account.cancelled = true; }
    public void onProgress(Consumer<Progress> callback) { synchronized (account) { account.listener=callback; } }
    public void onChange(Consumer<Change> journal, Runnable control) {
        synchronized (account) { account.journal=journal; account.control=control; }
    }

    /** A disk-backed job need not rewrite its entire progress snapshot for each
     * thousand search nodes. Keep per-operation charging and interactive control. */
    public void sampleProgress() {
        synchronized(account) {
            account.statusInterval=Math.clamp(limit()/1024,1024,65536);
            account.sampling=true;
        }
    }
    public Progress progress() {
        synchronized (account) {
            return new Progress(account.limits,account.used,account.counts,account.action,account.cancelled,
                    account.allocated,remaining(),account.reservations,METERING_VERSION);
        }
    }
    /** An artifact's archived budget cannot replace the currently bound root. */
    public void resume(Progress parent) {
        synchronized (account) {
            if (current()!=null && account==current().account) return;
            if (!account.limits.equals(parent.limits())) throw new IllegalArgumentException("Changed task limits");
            if (account.used==0 && account.reservations.isEmpty() || account.used==parent.used() &&
                    account.counts.isEmpty() && account.reservations.isEmpty()) account.restore(parent);
            else if (account.used<parent.used()) throw new IllegalArgumentException("Inconsistent budget checkpoint");
        }
    }

    // Candidates and iterations are ceilings on work already metered by the underlying operations.
    private static long cost(Kind kind,long amount) {
        if (amount<0) throw new IllegalArgumentException("Negative work");
        return switch (kind) { case CANDIDATE, ITERATION -> 0; default -> amount; };
    }
    private void publish(String event,Allocation hold,long actual) {
        account.lastPublished=account.used;
        if(account.sampling)account.lastSignal=System.nanoTime();
        if (account.journal==null && account.listener==null) return;
        var state=progress();
        if (account.journal!=null) account.journal.accept(new Change(event,hold,actual,state));
        if (account.listener!=null) account.listener.accept(state);
    }
    private void check(boolean poll) {
        if (poll && account.control!=null) account.control.run();
        if (cancelled()) throw new Stop("cancelled at " + account.action,true);
        if (expired()) throw new Stop("deadline at " + account.action,false);
    }
    public void checkpoint(String what) {
        synchronized (account) { account.action=what; check(true); }
    }
    private void require(Kind kind,long amount) {
        if (cost(kind,amount)>remaining()) throw limit("work",amount,remaining());
        if (amount>remaining(kind)) throw limit(kind.name(),amount,remaining(kind));
    }
    private Stop limit(String dimension,long amount,long available) {
        return new Stop(dimension+" limit at "+account.action+" (requested "+amount+", available "+available+")",false);
    }
    public void tick(long ticks) { spend(Kind.SIMULATION,ticks,"advance world"); }
    public void spend(Kind kind,String what) { spend(kind,1,what); }
    public void spend(Kind kind,long amount,String what) {
        synchronized (account) {
            account.action=what;
            long pending=account.used-account.lastPublished;
            boolean due=false;
            if(account.sampling && account.used>=account.nextProbe) {
                account.nextProbe=account.used+1024;
                due=System.nanoTime()-account.lastSignal>=150_000_000L;
            }
            boolean boundary=kind==Kind.CANDIDATE || kind==Kind.ITERATION || kind==Kind.SIMULATION ||
                    amount>=account.statusInterval-pending || due;
            check(boundary);
            if (kind==Kind.CANDIDATE && account.verificationDepth>0) return;
            require(kind,amount);
            account.counts.merge(kind,amount,Math::addExact);
            account.used+=cost(kind,amount);
            if (boundary) publish("work",null,amount);
        }
    }

    public final class Reservation {
        private final Allocation allocation;
        private long actual=-1;
        private Reservation(Allocation allocation) { this.allocation=allocation; }
        public String id() { return allocation.id(); }
        public long amount() { return allocation.amount(); }
        public void settle(long actual) {
            WorkBudget.this.settle(id(),actual);
            this.actual=actual;
        }
        /** An interrupted preview may have confirmed the first calls but lost one reply.
         * Charge that prefix and keep only the sent, unacknowledged call outstanding. */
        public void interruptedVerification(long confirmed,long pending) {
            synchronized (account) {
                if (allocation.kind()!=Kind.VERIFY || account.reservations.get(id())!=allocation ||
                        confirmed<0 || pending<=0 || pending>amount() || confirmed>amount()-pending)
                    throw new IllegalArgumentException("Invalid interrupted verification "+id());
                var unknown=new Allocation(id(),Kind.VERIFY,pending,allocation.action());
                account.reservations.put(id(),unknown);
                account.allocated-=amount()-pending;
                account.pending.merge(Kind.VERIFY,pending-amount(),Math::addExact);
                account.counts.merge(Kind.VERIFY,confirmed,Math::addExact);
                account.used+=confirmed;
                publish("partial",unknown,confirmed);
            }
        }
        long settledTicks(WorkBudget budget) {
            if (account!=budget.account || allocation.kind()!=Kind.SIMULATION || actual<0)
                throw new IllegalArgumentException("Missing simulation settlement");
            return actual;
        }
    }
    public Reservation reserve(Kind kind,long amount,String what) {
        synchronized (account) {
            account.action=what;
            check(true);
            require(kind,amount);
            return allocate(new Allocation(UUID.randomUUID().toString(),kind,amount,what));
        }
    }
    /** Admit the complete member before dispatch, but settle or retain each world independently. */
    public List<Reservation> reserveTrials(String runId, int attempt, List<Long> planned) {
        synchronized (account) {
            account.action="run "+runId;
            check(true);
            long total=0;
            for (long amount:planned) total=Math.addExact(total,cost(Kind.SIMULATION,amount));
            require(Kind.SIMULATION,total);
            var tickets=new ArrayList<Reservation>(planned.size());
            for (int i=0;i<planned.size();i++) {
                tickets.add(allocate(new Allocation(UUID.randomUUID().toString(),Kind.SIMULATION,planned.get(i),
                        "run "+runId+" trial "+i,runId,i,attempt)));
            }
            return List.copyOf(tickets);
        }
    }
    private Reservation allocate(Allocation hold) {
        account.reservations.put(hold.id(),hold);
        account.allocated+=cost(hold.kind(),hold.amount());
        account.pending.merge(hold.kind(),hold.amount(),Math::addExact);
        publish("allocated",hold,0);
        return new Reservation(hold);
    }
    /** A finished child must be settled even if its parent was cancelled while waiting for it. */
    public void settle(String id,long actual) {
        synchronized (account) {
            var hold=account.reservations.get(id);
            if (hold==null) {
                if (Objects.equals(account.settled.get(id),actual)) return;
                throw new IllegalArgumentException("Unknown allocation or conflicting receipt " + id);
            }
            if (actual<0 || actual>hold.amount()) throw new IllegalArgumentException("Actual work outside allocation " + id);
            account.reservations.remove(id);
            account.settled.put(id,actual);
            account.allocated-=cost(hold.kind(),hold.amount());
            account.pending.merge(hold.kind(),-hold.amount(),Math::addExact);
            account.counts.merge(hold.kind(),actual,Math::addExact);
            account.used+=cost(hold.kind(),actual);
            account.action=hold.action();
            publish("settled",hold,actual);
        }
    }
}
