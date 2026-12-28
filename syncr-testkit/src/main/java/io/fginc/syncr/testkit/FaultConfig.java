package io.fginc.syncr.testkit;

/**
 * Per-operation fault probabilities and bounds for {@link FaultyProvider} and
 * the client crash points. Probabilities are in [0, 1].
 *
 * @param partition chance per request that the client loses the provider for a while
 * @param partitionLength maximum ticks a partition lasts
 * @param lostPut chance a put stores nothing and reports {@code UNKNOWN}
 * @param unknownPut chance a successful put reports {@code UNKNOWN}
 * @param truncatedPut chance a put is visible truncated until it completes
 * @param visibilityDelay chance a stored object stays invisible for a while
 * @param delayLength maximum ticks of invisibility or truncation
 * @param staleListing chance a listing omits a visible object
 * @param duplicateEntry chance a listing repeats an entry
 * @param reorder chance a listing page is shuffled
 * @param crash chance the client dies at a durable boundary
 * @param pageSize names per listing page
 */
public record FaultConfig(
        double partition,
        int partitionLength,
        double lostPut,
        double unknownPut,
        double truncatedPut,
        double visibilityDelay,
        int delayLength,
        double staleListing,
        double duplicateEntry,
        double reorder,
        double crash,
        int pageSize) {

    public static FaultConfig none() {
        return new FaultConfig(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 4);
    }

    /** Every fault kind on, at rates that keep a 60-step run converging within the quiescence budget. */
    public static FaultConfig hostile() {
        return new FaultConfig(0.08, 3, 0.10, 0.15, 0.15, 0.30, 4, 0.20, 0.20, 0.30, 0.10, 3);
    }

    public FaultConfig withCrash(double probability) {
        return new FaultConfig(
                partition,
                partitionLength,
                lostPut,
                unknownPut,
                truncatedPut,
                visibilityDelay,
                delayLength,
                staleListing,
                duplicateEntry,
                reorder,
                probability,
                pageSize);
    }
}
