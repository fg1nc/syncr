/**
 * Orchestration (SYN-012, the M2 demonstrator): a {@link io.fginc.syncr.engine.Workspace}
 * ties a local root, its H2 state, the unlocked keys and a storage provider
 * together; {@link io.fginc.syncr.engine.Publisher} runs the durable
 * publication state machine of STATE-MACHINES.md section 1 with a crash point
 * at every boundary; {@link io.fginc.syncr.engine.Indexer} reads the
 * repository back through the model; {@link io.fginc.syncr.engine.Verifier}
 * checks it, {@link io.fginc.syncr.engine.Repairer} republishes damaged
 * current files, and {@link io.fginc.syncr.engine.Restorer} rebuilds a
 * clean destination.
 *
 * <p>Single client only: discovery of other actors, application to a live
 * root and conflicts arrive with M3.
 */
package io.fginc.syncr.engine;
