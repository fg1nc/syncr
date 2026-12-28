package io.fginc.syncr.engine;

import io.fginc.syncr.storage.spi.ListPage;
import io.fginc.syncr.storage.spi.ObjectKey;
import io.fginc.syncr.storage.spi.StorageProvider;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/** A read-only observation. A listing is never authoritative for deletion or write admission. */
public record RepositoryCapacity(long objects, long bytes) {
    @FunctionalInterface
    interface Listing {
        ListPage list(String namespace, Optional<String> cursor);
    }

    public static RepositoryCapacity observe(StorageProvider provider, int objectBytes) {
        return observe(provider::list, objectBytes);
    }

    static RepositoryCapacity observe(Listing listing, int objectBytes) {
        Walker walker = new Walker(listing);
        long total = 0;
        for (String root :
                Set.of("objects", "commits", "checkpoints", "membership", "maintenance", "meta", "recreated")) {
            int depth = switch (root) {
                case "commits", "maintenance" -> 2;
                case "objects", "checkpoints", "recreated" -> 1;
                default -> 0;
            };
            total = Math.addExact(total, walker.count(root, depth));
        }
        return new RepositoryCapacity(total, Math.multiplyExact(total, objectBytes));
    }

    /** Format v1 bounds depth. Deduplicate only within a namespace, including repeated children. */
    private static final class Walker {
        private final Listing listing;
        private int remainingPages = 1_000_000;

        Walker(Listing listing) {
            this.listing = listing;
        }

        long count(String namespace, int depth) {
            Set<String> names = new HashSet<>();
            Set<String> children = new HashSet<>();
            Set<String> seenTokens = new HashSet<>();
            Optional<String> cursor = Optional.empty();
            do {
                if (--remainingPages < 0) throw new EngineException("capacity report exceeded its page budget");
                ListPage page = listing.list(namespace, cursor);
                names.addAll(page.names());
                for (String child : page.childNamespaces()) {
                    try {
                        new ObjectKey(namespace, child);
                    } catch (IllegalArgumentException ex) {
                        throw new EngineException("invalid child namespace during capacity scan");
                    }
                    children.add(child);
                }
                cursor = page.nextToken();
                if (cursor.isPresent() && !seenTokens.add(cursor.get())) {
                    throw new EngineException("capacity listing returned a repeated page token");
                }
            } while (cursor.isPresent());
            if (depth == 0 && !children.isEmpty())
                throw new EngineException("unexpected namespace depth in capacity scan");
            long count = names.size();
            for (String child : children) count = Math.addExact(count, count(namespace + "/" + child, depth - 1));
            return count;
        }
    }
}
