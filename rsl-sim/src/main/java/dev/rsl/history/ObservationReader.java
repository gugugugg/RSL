package dev.rsl.history;

import com.google.gson.JsonObject;
import dev.rsl.core.ObservationJson;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Path;

/** Retain the archive reader API while sharing the decoder with portable projects. */
public final class ObservationReader {
    private ObservationReader() {}
    public static JsonObject read(Path file) throws IOException { return ObservationJson.read(file); }
    static JsonObject read(Reader input) throws IOException { return ObservationJson.read(input); }
}
