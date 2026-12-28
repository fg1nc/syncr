/**
 * The deterministic multi-client fault simulator (SYN-008).
 *
 * <p>Everything is driven by one seed: {@link io.fginc.syncr.testkit.StepGenerator}
 * produces the operations, {@link io.fginc.syncr.testkit.FaultyProvider}
 * decides partitions, lost responses, visibility delays, truncated uploads,
 * stale, duplicated and reordered listings, and
 * {@link io.fginc.syncr.testkit.SimulatedClient} plays the protocol's
 * publication and discovery rules at the model level, with crash points at
 * every durable boundary. {@link io.fginc.syncr.testkit.Simulation}
 * runs a scenario, heals the faults, drives the clients to quiescence and
 * compares every client's heads with {@link io.fginc.syncr.testkit.Oracle},
 * an independent from-scratch definition. A failure persists its seed and
 * steps; {@link io.fginc.syncr.testkit.Shrinker} minimizes them.
 *
 * <p>No wall clock, no threads, no filesystem: a run with the same seed and
 * steps always produces the same trace.
 */
package io.fginc.syncr.testkit;
