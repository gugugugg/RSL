package dev.rsl.compiler;

import com.google.gson.JsonObject;
import dev.rsl.core.Json;
import java.io.*;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Candidate stage names are stable across storage formats. Explicit exports use the requested suffix. */
public final class IrFiles {
    private IrFiles() {}
    private static final int BUFFER=65536;

    static Path output(Path directory,String stage) {
        return directory.resolve(stage+("layout".equals(stage)||"physical".equals(stage)?".json.gz":".json"));
    }

    /** A candidate's generated stage, including older packages with only the plain file. */
    public static Path stored(Path json) {
        var gzip=json.resolveSibling(json.getFileName()+".gz");
        return Files.isRegularFile(gzip)?gzip:json;
    }

    /** Existing --from and --compare callers may still supply the logical .json name. */
    public static Path locate(Path path) {
        return path.toString().endsWith(".json") && Files.notExists(path)?stored(path):path;
    }

    public static BufferedReader reader(Path file) throws IOException {
        if(!file.toString().endsWith(".gz"))return Files.newBufferedReader(file);
        var raw=Files.newInputStream(file);
        try {
            var gzip=new GZIPInputStream(raw,BUFFER);
            return new BufferedReader(new InputStreamReader(gzip,StandardCharsets.UTF_8.newDecoder()),BUFFER);
        } catch(IOException failure) {
            raw.close();
            throw failure;
        }
    }

    public static JsonObject read(Path file) throws IOException {
        try(var input=reader(file)) {return Json.GSON.fromJson(input,JsonObject.class);}
    }

    static WritableByteChannel channel(Path file) throws IOException {
        var raw=FileChannel.open(file,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,StandardOpenOption.WRITE);
        if(!file.toString().endsWith(".gz"))return raw;
        try {
            return Channels.newChannel(new GZIPOutputStream(Channels.newOutputStream(raw),BUFFER));
        } catch(IOException failure) {
            raw.close();
            throw failure;
        }
    }

    public static void write(Path file,JsonObject archive) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        try(var channel=channel(file);
            var writer=new BufferedWriter(Channels.newWriter(channel,StandardCharsets.UTF_8),BUFFER)) {
            Json.PRETTY.toJson(archive,writer);
            writer.write('\n');
        }
    }
}
