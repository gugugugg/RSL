package dev.rsl.compiler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.rsl.core.Scenario;
import java.util.List;
import java.util.Map;

/** Unplaced equations and the requests made by a bound test, before a candidate or spec exists. */
public record LogicPlan(String designId, String test, JsonObject model, List<Scenario.Trial> trials,
                        JsonObject parameters, JsonObject testParameters, JsonObject portTypes,
                        JsonArray pendingTeardown, Map<Integer,Map<Integer,Integer>> waitGroupEnds) {
    public LogicPlan(String designId, String test, JsonObject model, List<Scenario.Trial> trials,
                     JsonObject parameters, JsonObject testParameters, JsonObject portTypes) {
        this(designId,test,model,trials,parameters,testParameters,portTypes,new JsonArray(),Map.of());
    }

    public LogicPlan {
        trials=List.copyOf(trials);
    }

    /** A sequential check with the same timestamp need not belong to this expect all. */
    public int waitGroupEnd(int trialIndex,int checkIndex) {
        return waitGroupEnds.getOrDefault(trialIndex,Map.of()).getOrDefault(checkIndex,checkIndex);
    }
}
