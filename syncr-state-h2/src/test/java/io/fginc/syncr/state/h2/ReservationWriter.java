package io.fginc.syncr.state.h2;

/** Child of the crash test: reserves sequences in committed transactions and acknowledges each one, until killed. */
public final class ReservationWriter {

    public static void main(String[] args) {
        try (StateStore store = StateStore.open(ChildProcess.arg(args, 0))) {
            System.out.println("actor " + store.actor());
            while (true) {
                long seq = store.transaction(
                        tx -> tx.outbox().createIntent("crash-test").dot().sequence());
                System.out.println("reserved " + seq);
                System.out.flush();
            }
        }
    }
}
