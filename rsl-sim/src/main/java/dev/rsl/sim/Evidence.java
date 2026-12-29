package dev.rsl.sim;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

final class Evidence {
    static JsonObject json(Path path) throws IOException {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }

    static List<String> rows(Path path) throws IOException {
        List<String> lines = Files.readAllLines(path);
        require(!lines.isEmpty(), "Missing header in " + path);
        return lines.subList(1, lines.size());
    }

    static void require(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }

    static String text(JsonObject obj, String field) { return obj.get(field).getAsString(); }
    static int number(JsonObject obj, String field) { return obj.get(field).getAsInt(); }
    static boolean flag(JsonObject obj, String field) { return obj.get(field).getAsBoolean(); }
}
