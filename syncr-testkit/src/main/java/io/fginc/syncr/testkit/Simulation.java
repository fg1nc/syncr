package io.fginc.syncr.testkit;

import io.fginc.syncr.model.RepositoryPath;
import io.fginc.syncr.model.Version;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * Runs a scenario: scripted steps against faulty providers, then heals the
 * faults and drives every client to quiescence, then compares each client's
 * heads with the oracle over everything the store holds. Deterministic in
 * (seed, steps, config, client factory).
 */
public final class Simulation {

    public static final int QUIESCENCE_ROUNDS = 200;

    /** Builds a client; the default is the protocol-following {@link SimulatedClient}. */
    public interface ClientFactory {
        SimulatedClient create(int id, FaultyProvider provider, SimulatedClient.CrashPoints crashPoints, long seed);
    }

    public static final ClientFactory DEFAULT_CLIENTS = SimulatedClient::new;

    public record Result(boolean converged, String message, FaultStats stats, List<String> trace, int roundsToQuiesce) {
        public boolean failed() {
            return !converged;
        }
    }

    private Simulation() {}

    public static Result run(long seed, int clientCount, List<Step> steps, FaultConfig config) {
        return run(seed, clientCount, steps, config, DEFAULT_CLIENTS);
    }

    public static Result run(long seed, int clientCount, List<Step> steps, FaultConfig config, ClientFactory factory) {
        Random faults = new Random(seed * 31 + 7);
        VirtualClock clock = new VirtualClock();
        SharedStore store = new SharedStore();
        FaultStats stats = new FaultStats();
        List<String> trace = new ArrayList<>();
        List<FaultyProvider> providers = new ArrayList<>();
        List<SimulatedClient> clients = new ArrayList<>();
        boolean[] healed = {false};
        for (int i = 0; i < clientCount; i++) {
            FaultyProvider provider = new FaultyProvider(store, clock, faults, config, stats);
            providers.add(provider);
            SimulatedClient.CrashPoints crashPoints = point -> {
                if (!healed[0] && config.crash() > 0 && faults.nextDouble() < config.crash()) {
                    stats.record(FaultStats.Kind.CRASH);
                    throw new SimulatedCrash(point);
                }
            };
            clients.add(factory.create(i, provider, crashPoints, seed * 131 + i));
        }

        for (Step step : steps) {
            try {
                apply(clients, clock, step);
                trace.add(step.toString());
            } catch (SimulatedCrash crash) {
                trace.add(step + "  [" + crash.getMessage() + "]");
            } catch (RuntimeException e) {
                trace.add(step + "  [ERROR " + e + "]");
                return new Result(false, "step " + trace.size() + " raised " + e, stats, trace, 0);
            }
        }

        providers.forEach(FaultyProvider::heal);
        healed[0] = true;
        clock.advance(1_000);
        int rounds = 0;
        String previous = null;
        while (rounds < QUIESCENCE_ROUNDS) {
            rounds++;
            for (SimulatedClient client : clients) {
                client.publish();
                client.poll();
            }
            String signature = clients.stream().map(SimulatedClient::signature).reduce("", (a, b) -> a + "|" + b);
            if (signature.equals(previous)) {
                break;
            }
            previous = signature;
        }
        trace.add("heal; quiesced after " + rounds + " rounds");
        Optional<String> unpublished = clients.stream()
                .filter(SimulatedClient::hasPendingPublication)
                .map(c -> "c" + c.id())
                .reduce((a, b) -> a + "," + b);
        if (unpublished.isPresent()) {
            return new Result(
                    false,
                    "clients still have unpublished commits after healing: " + unpublished.get(),
                    stats,
                    trace,
                    rounds);
        }

        List<Version> everything = new ArrayList<>();
        store.allComplete().values().forEach(bytes -> CommitCodec.decode(bytes).ifPresent(everything::addAll));
        Map<RepositoryPath, Set<String>> expected = new TreeMap<>(Oracle.headsByPath(everything));
        for (SimulatedClient client : clients) {
            Map<RepositoryPath, Set<String>> actual = new TreeMap<>(client.headsByPath());
            if (!actual.equals(expected)) {
                return new Result(
                        false,
                        "c" + client.id() + " heads " + actual + " differ from oracle " + expected,
                        stats,
                        trace,
                        rounds);
            }
        }
        return new Result(true, "converged on " + expected.size() + " paths", stats, trace, rounds);
    }

    private static void apply(List<SimulatedClient> clients, VirtualClock clock, Step step) {
        SimulatedClient client = clients.get(step.client() % clients.size());
        switch (step.kind()) {
            case EDIT -> client.edit(new RepositoryPath(step.path()), step.text());
            case DELETE -> client.delete(new RepositoryPath(step.path()));
            case RESOLVE -> client.resolve(new RepositoryPath(step.path()), step.text());
            case PUBLISH -> client.publish();
            case POLL -> client.poll();
            case TICK -> clock.advance(1);
        }
    }

    /** Convenience for shrinking: the predicate a step list must keep satisfying. */
    public static Function<List<Step>, Boolean> failsWith(
            long seed, int clients, FaultConfig config, ClientFactory factory) {
        return steps -> run(seed, clients, steps, config, factory).failed();
    }
}
