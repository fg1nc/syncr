package io.fginc.syncr.testkit;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Greedy step-list minimization: repeatedly drops any single step whose
 * removal keeps the scenario failing, until no step can be dropped. Simple,
 * deterministic and good enough for the scenario sizes the suite uses.
 */
public final class Shrinker {

    private Shrinker() {}

    public static List<Step> shrink(List<Step> steps, Function<List<Step>, Boolean> stillFails) {
        List<Step> current = new ArrayList<>(steps);
        boolean progress = true;
        while (progress) {
            progress = false;
            for (int i = 0; i < current.size(); i++) {
                List<Step> candidate = new ArrayList<>(current);
                candidate.remove(i);
                if (stillFails.apply(candidate)) {
                    current = candidate;
                    progress = true;
                    i--;
                }
            }
        }
        return current;
    }
}
