package dev.rsl.history;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** A boundary's native tick occurs before pre, and its script actions before post. */
record Trace(Path directory, JsonObject meta, List<Frame> frames, int samples, int events) {
    record Frame(int gt, String phase, int seq, String text) {
        int order() {
            return 4 * gt + switch (phase) {
                case "tick" -> 0;
                case "pre" -> 1;
                case "action" -> 2;
                case "post" -> 3;
                default -> throw new IllegalArgumentException("Unknown phase " + phase);
            };
        }
        boolean boundary() { return seq == 0; }
        JsonObject event() {
            var f = text.split("\t");
            return Json.obj("seq", seq, "kind", f[3], "lane", f[4],
                    "x", Integer.parseInt(f[5]), "y", 129, "z", f[4].equals("A") ? 3 : 7,
                    "before", f[6], "after", f[7]);
        }
    }

    static Trace load(Path folder) throws IOException {
        var meta = Json.read(folder.resolve("measurement.json"));
        var samples = Files.readAllLines(folder.resolve("states.tsv"));
        var events = Files.readAllLines(folder.resolve("events.rsev"));
        var frames = new ArrayList<Frame>();
        for (String row : samples.subList(1, samples.size())) {
            var f = row.split("\t", 3);
            frames.add(new Frame(Integer.parseInt(f[0]), f[1], 0, row));
        }
        for (String row : events.subList(1, events.size())) {
            var f = row.split("\t", 4);
            frames.add(new Frame(Integer.parseInt(f[1]), f[2], Integer.parseInt(f[0]), row));
        }
        frames.sort(Comparator.comparingInt(Frame::order));
        return new Trace(folder, meta, frames, samples.size() - 1, events.size() - 1);
    }

    int integer(String key) { return meta.get(key).getAsInt(); }
    String field(String key) { return meta.has(key) ? meta.get(key).getAsString() : ""; }

    private static Map<Pos,String> blocks(JsonObject run) {
        var states = new TreeMap<Pos,String>();
        for (var cell : run.getAsJsonArray("initialBlocks")) {
            states.put(Json.GSON.fromJson(cell, Pos.class), cell.getAsJsonObject().get("state").getAsString());
        }
        return states;
    }

    private static void apply(Map<Pos,String> states, JsonObject event) {
        var p = Json.GSON.fromJson(event, Pos.class);
        var after = event.get("after").getAsString();
        switch (event.get("kind").getAsString()) {
            case "drive" -> {
                if (Boolean.parseBoolean(after)) states.put(p, "Block{minecraft:redstone_block}");
                else states.remove(p);
            }
            case "power", "repeater" -> {
                var prop = event.get("kind").getAsString().equals("power") ? "power=" : "powered=";
                var before = event.get("before").getAsString();
                states.computeIfPresent(p, (key, value) -> value.replace(prop + before, prop + after));
            }
        }
    }

    String gap() {
        int first = integer("startedAt");
        int cursor = integer("initialEventCursor");
        if (integer("endAt") != 40 || samples != 2 * (41 - first)) return "boundaryCount";
        int index = 0;
        for (var f : frames) {
            if (f.boundary()) {
                if (f.gt != first + index / 2 || !f.phase.equals(index % 2 == 0 ? "pre" : "post")) return "boundaryOrder";
                index++;
            } else if (f.seq != ++cursor) return "eventOrder";
        }
        return cursor == integer("lastEvent") ? null : "eventCount";
    }

    JsonObject difference(Trace other) {
        for (String key : List.of("profileId", "fixture", "conditions", "script")) {
            if (!Objects.equals(meta.get(key), other.meta.get(key))) {
                return Json.obj("kind", key, "reference", meta.get(key), "actual", other.meta.get(key));
            }
        }
        var referenceBlocks = blocks(meta);
        for (var f : frames) {
            if (f.boundary() && f.gt == other.integer("startedAt")) break;
            if (!f.boundary()) apply(referenceBlocks, f.event());
        }
        var initialBlocks = blocks(other.meta);
        if (!referenceBlocks.equals(initialBlocks)) {
            return Json.obj("kind", "blocks", "gt", other.integer("startedAt"), "phase", "pre",
                    "reference", referenceBlocks, "actual", initialBlocks);
        }
        var expected = frames.stream().filter(f -> f.boundary() ? f.gt >= other.integer("startedAt")
                : f.seq > other.integer("initialEventCursor")).toList();
        for (int i = 0; i < Math.max(expected.size(), other.frames.size()); i++) {
            Frame a = i < expected.size() ? expected.get(i) : null;
            Frame b = i < other.frames.size() ? other.frames.get(i) : null;
            if (!Objects.equals(a, b)) {
                Frame key = a == null ? b : a;
                return Json.obj("kind", key.boundary() ? "state" : "event", "gt", key.gt, "phase", key.phase,
                        "seq", key.seq, "reference", a == null ? "<end>" : a.text, "actual", b == null ? "<end>" : b.text);
            }
        }
        if (gap() != null || other.gap() != null) return Json.obj("kind", "coverage", "reference", gap(), "actual", other.gap());
        return null;
    }

    /** Keep a standalone event file. The initial frame is complete, later frames contain changed observations only. */
    void index() throws IOException {
        String[] names;
        try (var reader = Files.newBufferedReader(directory.resolve("states.tsv"))) {
            names = reader.readLine().split("\t");
        }
        var prior = new HashMap<String, String>();
        try (var writer = Files.newBufferedWriter(directory.resolve("history.rsev"))) {
            writer.write(Json.GSON.toJson(Json.obj("format", "rsl.observed-world/1", "run", meta)) + "\n");
            for (var frame : frames) {
                var row = Json.obj("gt", frame.gt, "phase", frame.phase);
                if (frame.boundary()) {
                    var fields = frame.text.split("\t");
                    var delta = new JsonObject();
                    for (int i = 2; i < names.length; i++) {
                        if (!fields[i].equals(prior.put(names[i], fields[i]))) delta.addProperty(names[i], fields[i]);
                    }
                    row.add("delta", delta);
                } else {
                    row.add("event", frame.event());
                }
                writer.write(Json.GSON.toJson(row) + "\n");
            }
        }
    }

    static JsonObject view(Path folder, int gt, String phase) throws IOException {
        try (var reader = Files.newBufferedReader(folder.resolve("history.rsev"))) {
            var run = JsonParser.parseString(reader.readLine()).getAsJsonObject().getAsJsonObject("run");
            var current = new JsonObject();
            var states = blocks(run);
            var events = new ArrayList<JsonObject>();
            for (String text; (text = reader.readLine()) != null;) {
                var row = JsonParser.parseString(text).getAsJsonObject();
                if (row.has("event")) {
                    apply(states, row.getAsJsonObject("event"));
                    if (row.get("gt").getAsInt() == gt) events.add(row);
                } else {
                    row.getAsJsonObject("delta").entrySet().forEach(e -> current.add(e.getKey(), e.getValue()));
                    if (row.get("gt").getAsInt() == gt && phase.equals(row.get("phase").getAsString())) {
                        var cells = states.entrySet().stream().map(e -> Json.obj("x", e.getKey().x(), "y", e.getKey().y(),
                                "z", e.getKey().z(), "state", e.getValue())).toList();
                        return Json.obj("level", "L1", "runId", run.get("runId"), "gt", gt, "phase", phase,
                                "blocks", cells, "state", current, "events", events);
                    }
                }
            }
            throw new IOException("No recorded " + phase + "(" + gt + ") in " + folder);
        }
    }
}
