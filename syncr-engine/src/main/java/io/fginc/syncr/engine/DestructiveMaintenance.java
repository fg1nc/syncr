package io.fginc.syncr.engine;

/** The current provider contract cannot prove a complete membership view or all-writer quiescence. */
final class DestructiveMaintenance {
    private DestructiveMaintenance() {}

    static EngineException refused() {
        return new EngineException("automatic physical deletion is disabled: provider listings cannot prove complete "
                + "membership and all-writer quiescence; keep the dry-run report or export to a new repository, "
                + "and retain the old objects until an external all-client shutdown and backup are verified");
    }
}
