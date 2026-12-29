package dev.rsl.farm;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** Re-evaluate raw ordered native events and terminal inventories, independently of the game process. */
public final class FarmCheck {
    private FarmCheck() {}

    private record Sample(int gt, int floor, int hoppers, int box, int mixed, int mixedBox, int filtered,
                          int foreign, int eligible, int passes, int targetInCap, int othersInCap, boolean atStation) {}

    private static int n(JsonObject o, String key) { return o.get(key).getAsInt(); }
    private static String text(JsonObject o, String key) { return o.get(key).getAsString(); }

    public static JsonObject check(Path file) throws IOException {
        var log = Json.read(file);
        var report = new JsonObject();
        for (String key : List.of("candidateId","profileId","designId","source","runId","mode","levelSeed","trialSeed",
                "afk","chunkX","chunkZ","elapsedMs","window","measurementOnly","client","clientMode","targetMode",
                "target","cellCount","fault","warmup","minecraft","originY")) {
            report.add(key,log.get(key));
        }
        try {
            evaluate(log,report);
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException broken) {
            report.addProperty("evidence","INCONCLUSIVE");
            report.addProperty("reason",broken.getMessage());
            if (!log.get("measurementOnly").getAsBoolean()) report.addProperty("status","INCONCLUSIVE");
        }
        return report;
    }

    private static void evaluate(JsonObject raw, JsonObject report) {
        var samples = Json.GSON.fromJson(raw.get("samples"),Sample[].class);
        var events = Json.GSON.fromJson(raw.get("events"),JsonObject[].class);
        String mode = text(raw,"mode");
        boolean natural = raw.get("measurementOnly").getAsBoolean();
        boolean loaded = mode.equals("farm-empty") || mode.equals("farm-loaded");
        int window = n(raw,"window");
        if (samples.length != window+1 || events.length == 0 || !text(events[0],"kind").equals("baseline"))
            throw new IllegalStateException("Incomplete sample window or baseline");
        int old = n(events[0],"floor") + n(events[0],"hoppers");
        int initialBox = n(events[0],"output");
        var receipts = new BatchLedger(old);
        var mixed = new BatchLedger(16);
        var born = new HashMap<String,Integer>();
        var entry = new HashMap<String,Integer>();
        var death = new HashSet<String>();
        var settled = new HashSet<String>();
        var drops = new HashSet<String>();
        var fail = new ArrayList<String>();
        var missing = new LinkedHashSet<String>();
        int index = 0, generated = 0, fixed = 0, split = 0, roots = 0, offsite = 0, lastDrop = 0;
        int participationTicks = 0, capTicks = 0, stock = 0, combined = 0;
        var observedInventory = new HashMap<String,Integer>();
        BatchLedger.Range atEight = null;
        for (int gt = 0; gt <= window; gt++) {
            Sample sample = samples[gt];
            if (sample.gt() != gt) throw new IllegalStateException("Discontinuous farm sample " + gt);
            if (gt > 0 && natural) {
                if (sample.eligible()==1 && sample.atStation()) participationTicks++;
                if (sample.targetInCap()>0 && sample.passes()==1 && sample.othersInCap()==0) capTicks++;
                if (loaded && (sample.eligible()!=0 || sample.passes()!=0 || sample.targetInCap()!=0))
                    missing.add("Loaded-only arm has eligible players");
            }
            while (index < events.length && n(events[index],"gt")==gt) {
                var event = events[index++];
                if (n(event,"seq") != index) throw new IllegalStateException("Missing event near sequence " + index);
                String kind = text(event,"kind");
                String id = event.has("uuid") ? text(event,"uuid") : "";
                switch (kind) {
                    case "inventory" -> {
                        String location = text(event,"container");
                        if (observedInventory.getOrDefault(location,0) != n(event,"before"))
                            missing.add("Discontinuous inventory flow at " + location);
                        observedInventory.put(location,n(event,"after"));
                    }
                    case "stock" -> stock = n(event,"count");
                    case "merge" -> combined = n(event,"combined");
                    case "feed" -> {
                        if (natural) missing.add("Injection during a natural observation");
                        if (text(event,"purpose").equals("collection")) {
                            fixed += n(event,"count");
                            receipts.issue(id, gt, gt+1200, n(event,"count"));
                        }
                    }
                    case "inject", "natural", "split" -> {
                        if (kind.equals("split")) {
                            split++;
                            if (!death.contains(text(event,"parent"))) missing.add("Unobserved split parent");
                        } else {
                            roots++;
                            if (natural != kind.equals("natural")) missing.add("Unexpected slime source");
                            if (natural && (!event.get("targetInPass").getAsBoolean()
                                    || !event.get("platform").getAsBoolean()
                                    || n(event,"chunkX")!=n(raw,"chunkX") || n(event,"chunkZ")!=n(raw,"chunkZ")))
                                missing.add("Unattributed platform birth");
                        }
                        if (born.put(id,gt)!=null) missing.add("Duplicate slime identity");
                    }
                    case "offsite" -> offsite++;
                    case "entered" -> {
                        if (!born.containsKey(id) || entry.put(id,gt)!=null) missing.add("Missing prior spawn");
                        if (!natural && gt-born.get(id)>1200) fail.add("Late pit arrival " + id);
                    }
                    case "death" -> {
                        if (!born.containsKey(id) || !death.add(id)) missing.add("Unattributed death");
                        if (!natural && (!entry.containsKey(id) || !event.get("inside").getAsBoolean()
                                || gt-entry.get(id)>400)) fail.add("Missing or late kill in pit " + id);
                    }
                    case "drop" -> {
                        String owner = text(event,"mob");
                        if (!death.contains(owner) || settled.contains(owner) || !drops.add(id))
                            missing.add("Invalid death settlement order");
                        int count = n(event,"count");
                        generated += count;
                        lastDrop = gt;
                        receipts.issue(id,gt,natural ? window : gt+1200,count);
                    }
                    case "settled" -> {
                        if (!death.contains(id) || !settled.add(id)) missing.add("Unattributed settlement");
                    }
                    case "unattributed" -> missing.add("Foreign floor items");
                }
            }
            if (observedInventory.getOrDefault("box",0) != sample.box()
                    || observedInventory.getOrDefault("mixedBox",0) != sample.mixedBox()
                    || observedInventory.getOrDefault("mixed",0) != sample.mixed()
                    || observedInventory.getOrDefault("filter",0) != sample.filtered())
                missing.add("Inventory trace and sample disagree");
            receipts.observe(gt,sample.box()-initialBox);
            if (!natural) {
                if (gt==0) mixed.issue("mixed",0,window,8);
                mixed.observe(gt,sample.mixedBox());
                if (sample.mixedBox()==8 && atEight==null) atEight=mixed.newDeliveries();
                if (sample.mixed()+sample.mixedBox()!=24) missing.add("Mixed inventory discrepancy");
            }
        }
        if (events.length!=index || !settled.equals(death)) missing.add("Incomplete event history");
        var end = samples[window];
        int delivered = end.box()-initialBox;
        int net = delivered+end.floor()+end.hoppers()-old;
        int unknown = generated+fixed-net;
        if (unknown!=0) missing.add("Unreconciled item balance");
        var batches = receipts.receipts();
        report.add("sources",obj("slimes",roots,"offspring",split,"offsite",offsite,"entered",entry.size(),
                "deaths",death.size(),"settlements",settled.size(),"generated",generated,"fixed",fixed));
        report.add("stock",obj("oldInTransit",old,"net",net,"arrivals",delivered,"pendingFloor",end.floor(),
                "pendingHoppers",end.hoppers(),"unreconciled",unknown,"newDelivered",receipts.newDeliveries()));
        report.add("batches",Json.GSON.toJsonTree(batches));
        if (natural) {
            boolean roles = loaded ? text(raw,"target").equals("none") :
                    text(raw,"targetMode").equals("survival") && !text(raw,"target").equals("none");
            String expectedMode = switch (mode) {
                case "farm-real" -> "survival";
                case "farm-virtual","farm-loaded" -> "spectator";
                default -> "none";
            };
            if (!roles || !expectedMode.equals(text(raw,"clientMode"))) missing.add("Wrong player role");
            if (!expectedMode.equals("none")) {
                boolean isReference = text(raw,"clientId").equals(text(raw,"target"));
                if (!raw.get("clientConnected").getAsBoolean() || isReference!=mode.equals("farm-real")
                        || raw.get("targetRegistered").getAsBoolean()==loaded)
                    missing.add("Client and target identity mismatch");
            }
            if (loaded ? roots+offsite>0 : participationTicks!=window || capTicks!=window)
                missing.add("Missing spawn participation evidence");
            report.add("participation",obj("eligibleTicks",participationTicks,"localCapTicks",capTicks));
            var bounds = receipts.newDeliveries();
            report.add("perGameHour",obj("minimum",bounds.minimum()*72000.0/window,"maximum",bounds.maximum()*72000.0/window));
        } else {
            if (fixed!=8 || samples[399].box()-initialBox!=8) fail.add("Fixed batch did not reach output before mob trial");
            if (end.filtered()!=9 || end.foreign()!=3) fail.add("Filter accepted foreign items or missed slime balls");
            if (stock!=16 || combined!=24 || end.mixedBox()!=24 || atEight==null
                    || atEight.minimum()!=0 || atEight.maximum()!=8 || mixed.newDeliveries().minimum()!=8)
                fail.add("Mixed inventory assay failed");
            report.add("mix",obj("old",stock,"combined",combined,"atEight",atEight,"arrivals",end.mixedBox(),
                    "net",end.mixedBox()+end.mixed()-stock,"newDelivered",mixed.newDeliveries()));
            report.add("filter",obj("newAccepted",end.filtered()-1,"foreignRemaining",end.foreign()));
            if (roots!=8 || split==0) missing.add("Injection or split path not exercised");
            if (entry.size()!=born.size() || death.size()!=born.size()) fail.add("Unfinished transport or kill");
            if (generated==0) missing.add("No actual slime-ball drops");
            if (batches.stream().anyMatch(b -> b.status().equals("FAIL"))
                    || (window>=lastDrop+1200 && delivered<generated+fixed))
                fail.add("Actual drops failed to reach the output by their deadline");
            if (batches.stream().anyMatch(b -> b.status().equals("INCONCLUSIVE"))) missing.add("Uncertain batch attribution");
            report.addProperty("status",!fail.isEmpty() ? "FAIL" : !missing.isEmpty() ? "INCONCLUSIVE" : "PASS");
        }
        report.addProperty("evidence",missing.isEmpty()?"COMPLETE":"INCONCLUSIVE");
        report.add("failures",Json.GSON.toJsonTree(fail));
        report.add("missing",Json.GSON.toJsonTree(missing));
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 2) throw new IllegalArgumentException("FarmCheck <report.json> <farm.json or directory>...");
        var trials = new ArrayList<JsonObject>();
        for (int i=1; i<args.length; i++) {
            try (var paths = Files.walk(Path.of(args[i]))) {
                for (var file : paths.filter(p -> p.getFileName().toString().equals("farm.json")).sorted().toList()) {
                    if (!Json.read(file).has("samples")) continue;
                    var report = check(file);
                    trials.add(report);
                    System.out.println(text(report,"runId")+" "+text(report,"mode")+" "
                            +(report.has("status")?text(report,"status"):text(report,"evidence"))
                            +" "+report.get("sources")+" "+report.get("stock")+" "+report.get("failures")+" "+report.get("missing"));
                }
            }
        }
        if (trials.isEmpty()) throw new IOException("No farm measurements found");
        var statistics = FarmStats.summarize(trials);
        Json.write(Path.of(args[0]),obj("A05",FarmStats.coverage(trials,statistics),
                "trials",trials,"statistics",statistics));
    }
}
