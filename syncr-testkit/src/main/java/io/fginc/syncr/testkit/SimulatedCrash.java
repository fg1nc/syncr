package io.fginc.syncr.testkit;

/** Thrown at a durable boundary when the fault plan kills the client there; the harness records it and moves on. */
public final class SimulatedCrash extends RuntimeException {

    public SimulatedCrash(String point) {
        super("crashed at " + point);
    }
}
