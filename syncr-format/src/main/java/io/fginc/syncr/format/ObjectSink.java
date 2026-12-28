package io.fginc.syncr.format;

import java.io.IOException;

/**
 * Where a writer hands each sealed object the moment it exists, in upload
 * order. A publication is never held in memory as a whole: the sink is the
 * spool, and the writer keeps at most one object at a time.
 */
@FunctionalInterface
public interface ObjectSink {

    void accept(SealedObject object) throws IOException;
}
