package io.fginc.syncr.testkit;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Seeded operation generator: a few paths and a small content pool so equal-content and conflict cases are common. */
public final class StepGenerator {

    private static final List<String> PATHS = List.of("notes.txt", "docs/plan.md", "img/logo.png");
    private static final List<String> TEXTS = List.of("alpha", "beta", "gamma", "delta");

    private StepGenerator() {}

    public static List<Step> generate(long seed, int clients, int count) {
        Random rng = new Random(seed);
        List<Step> steps = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int client = rng.nextInt(clients);
            int roll = rng.nextInt(100);
            String path = PATHS.get(rng.nextInt(PATHS.size()));
            String text = TEXTS.get(rng.nextInt(TEXTS.size()));
            Step.Kind kind;
            if (roll < 30) {
                kind = Step.Kind.EDIT;
            } else if (roll < 38) {
                kind = Step.Kind.DELETE;
            } else if (roll < 44) {
                kind = Step.Kind.RESOLVE;
            } else if (roll < 66) {
                kind = Step.Kind.PUBLISH;
            } else if (roll < 88) {
                kind = Step.Kind.POLL;
            } else {
                kind = Step.Kind.TICK;
            }
            steps.add(
                    switch (kind) {
                        case EDIT, RESOLVE -> new Step(client, kind, path, text);
                        case DELETE -> new Step(client, kind, path, null);
                        case PUBLISH, POLL -> new Step(client, kind, null, null);
                        case TICK -> new Step(0, kind, null, null);
                    });
        }
        return steps;
    }
}
