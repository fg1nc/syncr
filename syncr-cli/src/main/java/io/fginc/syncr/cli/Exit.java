package io.fginc.syncr.cli;

/** Process exit codes. 0 and 2 follow picocli's defaults; the rest are syncr's. */
public final class Exit {

    public static final int OK = 0;
    public static final int FAILURE = 1;
    public static final int USAGE = 2;
    /** The command exists in the plan but its milestone has not shipped. */
    public static final int NOT_YET_IMPLEMENTED = 3;

    private Exit() {}
}
