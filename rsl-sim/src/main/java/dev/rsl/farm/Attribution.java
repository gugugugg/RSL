package dev.rsl.farm;

import com.google.gson.JsonObject;
import dev.rsl.core.FlowLedger;

/** User-facing read-only entry point for externally recorded movements. */
public final class Attribution {
    private Attribution() {}
    public static JsonObject review(JsonObject request) { return FlowLedger.review(request); }
}
