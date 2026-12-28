package io.fginc.syncr.storage.spi;

import java.util.List;
import java.util.Optional;

/**
 * One page of a listing: object names directly in the namespace, and the
 * child namespaces directly beneath it (a provider maps namespaces to
 * directories or key prefixes, so children are observable the same way). A
 * listing is an observation, not a snapshot: names may repeat or arrive out
 * of order across pages, and a name can be missing until a later listing.
 * Callers deduplicate and finish pagination before acting. Both object names
 * and child namespaces may arrive on any page; neither collection is complete
 * until every page has been consumed.
 */
public record ListPage(List<String> names, List<String> childNamespaces, Optional<String> nextToken) {

    public ListPage {
        names = List.copyOf(names);
        childNamespaces = List.copyOf(childNamespaces);
    }

    public ListPage(List<String> names, Optional<String> nextToken) {
        this(names, List.of(), nextToken);
    }

    public boolean isLast() {
        return nextToken.isEmpty();
    }
}
