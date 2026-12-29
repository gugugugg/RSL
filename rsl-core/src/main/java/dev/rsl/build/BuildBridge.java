package dev.rsl.build;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.rsl.core.Json;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Set;

/** Local API client. The grant stays on the game host and is never part of a project export. */
public final class BuildBridge {
    private BuildBridge() {}
    public static final Set<String> OPERATIONS = Set.of(
            "projection_preview","build_plan","build_apply","build_resume","build_status");

    public static JsonObject call(Path grantFile, String operation, JsonObject args) throws IOException {
        return request(Json.read(grantFile),operation,args);
    }

    static JsonObject request(JsonObject grant, String operation, JsonObject args) throws IOException {
        if (!OPERATIONS.contains(operation)) throw new IllegalArgumentException("Unknown building operation");
        try (var socket = new Socket(InetAddress.getLoopbackAddress(),grant.get("port").getAsInt());
             var out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(),StandardCharsets.UTF_8));
             var in = new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.UTF_8))) {
            var payload = Json.obj("sessionId",grant.get("sessionId"),"operation",operation,"args",args);
            out.write(Json.GSON.toJson(payload));
            out.newLine();
            out.flush();
            String response = in.readLine();
            if (response == null) throw new IOException("Game session closed");
            return JsonParser.parseString(response).getAsJsonObject();
        }
    }
}
