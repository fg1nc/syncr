package io.fginc.syncr.state.h2;

/** Child of the ownership test: tries to open a root another process holds and reports what happened. */
public final class SecondOpener {

    public static void main(String[] args) {
        try (StateStore store = StateStore.open(ChildProcess.arg(args, 0))) {
            System.out.println("OWNED " + store.actor());
        } catch (StateException.RootAlreadyOwned e) {
            System.out.println("REFUSED " + e.getMessage());
        }
    }
}
