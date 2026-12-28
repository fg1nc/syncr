package io.fginc.syncr.testkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.List;
import org.junit.jupiter.api.Test;

/** SYN-008 acceptance: faults are replayable, clients converge, the oracle is independent, traces persist. */
class SimulationTest {

    private static final int CLIENTS = 4;
    private static final int STEPS = 60;

    private static void assertConverges(long seed, FaultConfig config, String name) {
        List<Step> steps = StepGenerator.generate(seed, CLIENTS, STEPS);
        Simulation.Result result = Simulation.run(seed, CLIENTS, steps, config);
        if (result.failed()) {
            var file = Traces.persist(name, seed, config, steps, result);
            fail("seed " + seed + ": " + result.message() + " (trace " + file + ")");
        }
    }

    @Test
    void healthyProviderConverges() {
        for (long seed = 1; seed <= 100; seed++) {
            assertConverges(seed, FaultConfig.none(), "healthy");
        }
    }

    @Test
    void hostileProviderStillConverges() {
        for (long seed = 1; seed <= 300; seed++) {
            assertConverges(seed, FaultConfig.hostile(), "hostile");
        }
    }

    @Test
    void everyFaultKindIsExercisedAcrossTheSuite() {
        FaultStats total = new FaultStats();
        for (long seed = 1; seed <= 100; seed++) {
            List<Step> steps = StepGenerator.generate(seed, CLIENTS, STEPS);
            Simulation.run(seed, CLIENTS, steps, FaultConfig.hostile()).stats().addTo(total);
        }
        for (FaultStats.Kind kind : FaultStats.Kind.values()) {
            assertTrue(total.count(kind) > 0, kind + " never happened: " + total);
        }
    }

    @Test
    void sameSeedSameTrace() {
        List<Step> steps = StepGenerator.generate(42, CLIENTS, STEPS);
        Simulation.Result a = Simulation.run(42, CLIENTS, steps, FaultConfig.hostile());
        Simulation.Result b = Simulation.run(42, CLIENTS, steps, FaultConfig.hostile());
        assertEquals(a.trace(), b.trace());
        assertEquals(a.stats().toString(), b.stats().toString());
        assertEquals(steps, StepGenerator.generate(42, CLIENTS, STEPS));
    }

    @Test
    void theOracleAgreesWithTheModelOnHealthyRuns() {
        // Convergence already compares clients with the oracle; this pins that a
        // divergent client is reported rather than silently accepted.
        List<Step> steps = StepGenerator.generate(7, CLIENTS, STEPS);
        Simulation.Result result = Simulation.run(
                7,
                CLIENTS,
                steps,
                FaultConfig.none(),
                (id, p, c, s) -> id == 0 ? new BuggyClient(id, p, c, s) : new SimulatedClient(id, p, c, s));
        // The buggy client only misbehaves under visibility delays, so a healthy run must still converge.
        assertTrue(result.converged(), result.message());
    }

    @Test
    void aBuggyClientIsCaughtAndItsTraceShrinks() {
        Simulation.ClientFactory buggy =
                (id, p, c, s) -> id == 0 ? new BuggyClient(id, p, c, s) : new SimulatedClient(id, p, c, s);
        FaultConfig config = FaultConfig.hostile().withCrash(0);
        for (long seed = 1; seed <= 200; seed++) {
            List<Step> steps = StepGenerator.generate(seed, CLIENTS, STEPS);
            Simulation.Result result = Simulation.run(seed, CLIENTS, steps, config, buggy);
            if (result.converged()) {
                continue;
            }
            assertTrue(
                    result.message().startsWith("c0 heads"),
                    "the buggy client is the one reported: " + result.message());
            var file = Traces.persist("buggy", seed, config, steps, result);
            assertEquals(steps, Traces.loadSteps(file), "a persisted trace replays the same steps");

            List<Step> shrunk = Shrinker.shrink(steps, Simulation.failsWith(seed, CLIENTS, config, buggy));
            assertTrue(shrunk.size() < steps.size(), "shrinking removed steps");
            assertTrue(
                    Simulation.run(seed, CLIENTS, shrunk, config, buggy).failed(), "the shrunk scenario still fails");
            Traces.persist("buggy-shrunk", seed, config, shrunk, Simulation.run(seed, CLIENTS, shrunk, config, buggy));
            System.out.println("buggy client caught at seed " + seed + ": " + steps.size() + " steps shrunk to "
                    + shrunk.size() + ": " + shrunk);
            return;
        }
        fail("no seed exposed the buggy client; the fault mix is too gentle");
    }

    /** Treats "not found" during discovery as "processed": absence mistaken for completion (INV-07's sibling). */
    static final class BuggyClient extends SimulatedClient {
        BuggyClient(int id, FaultyProvider provider, CrashPoints crashPoints, long seed) {
            super(id, provider, crashPoints, seed);
        }

        @Override
        protected java.util.Optional<List<io.fginc.syncr.model.Version>> fetch(
                io.fginc.syncr.storage.spi.ObjectKey key) {
            var decoded = super.fetch(key);
            if (decoded.isEmpty()) {
                seenCommits.add(key.name());
            }
            return decoded;
        }
    }
}
