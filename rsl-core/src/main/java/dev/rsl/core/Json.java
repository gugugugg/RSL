package dev.rsl.core;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.UUID;

public final class Json {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    public static final Gson PRETTY = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private Json() {}
    public static JsonObject obj(Object... args) {
        var o = new JsonObject();
        for (int i=0; i<args.length; i+=2) o.add((String) args[i], GSON.toJsonTree(args[i+1]));
        return o;
    }
    public static <T> T read(Path p, Class<T> type) throws IOException {
        try (var r = Files.newBufferedReader(p)) { return GSON.fromJson(r, type); }
    }
    public static JsonObject read(Path p) throws IOException { return read(p, JsonObject.class); }
    public static void write(Path p, Object value) throws IOException {
        Files.createDirectories(p.toAbsolutePath().getParent());
        try (var w = Files.newBufferedWriter(p)) { PRETTY.toJson(value,w); w.write('\n'); }
    }
    public static String id(String prefix) { return prefix + "-" + UUID.randomUUID(); }
}
