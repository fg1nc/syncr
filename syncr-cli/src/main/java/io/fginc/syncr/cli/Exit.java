package io.fginc.syncr.cli;

/** Process exit codes. 0 and 2 follow picocli's defaults; the rest are syncr's. */
public final class Exit {

    public static final int OK = 0;
    public static final int FAILURE = 1;
    public static final int USAGE = 2;
    /** The command exists in the plan but its milestone has not shipped. */
    public static final int NOT_YET_IMPLEMENTED = 3;

    /**
     * A daemon run by launchd closed so that launchd starts the version installed in its place.
     * launchd starts a job again only after a status other than 0.
     */
    public static final int RESTART = 75;

    private Exit() {}
}
