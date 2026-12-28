package io.fginc.syncr.model;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * How a set of heads is shown on a filesystem (PROTOCOL.md section 4).
 *
 * <ul>
 *   <li>Heads with the same presented state are presented once: identical bytes
 *       and executable bit are not a conflict a user can act on, whatever their
 *       timestamps ({@link Version#presentedState()}). They stay separate
 *       versions in history, and the next edit names every member as a parent.</li>
 *   <li>The group's representative supplies the metadata shown at the path,
 *       including its mtime. Because the representative is the lowest version
 *       id, every client picks the same one without consulting a clock.</li>
 *   <li>A content head always wins the normal path over a tombstone.</li>
 *   <li>Among content heads, the lowest version id of each group's
 *       representative decides. The ordering is deterministic and never
 *       discards anything; the other groups become conflict artifacts.</li>
 * </ul>
 *
 * @param normalPath the presented head that occupies the user's path, absent when only tombstones remain
 * @param presented every presented head, normal path first
 */
public record Projection(Optional<PresentedHead> normalPath, List<PresentedHead> presented) {

    /** One presented state and the concurrent versions that share it. */
    public record PresentedHead(Version representative, Set<Version> members) {

        public Version.PresentedState state() {
            return representative.presentedState();
        }

        public boolean isTombstone() {
            return representative.kind() == Kind.TOMBSTONE;
        }

        /**
         * True when this group collapsed members that disagree about mtime, so
         * the path shows the representative's timestamp rather than the one the
         * local device wrote. The CLI says so; a silent change of a timestamp
         * is the cost ADR-005 accepts, not one it hides.
         */
        public boolean collapsedDifferingTimestamps() {
            String shown = representative.attributes().entries().get(Attributes.MTIME);
            return members.stream()
                    .map(m -> m.attributes().entries().get(Attributes.MTIME))
                    .anyMatch(m -> !Objects.equals(m, shown));
        }
    }

    private static final Comparator<Version> BY_ID = Comparator.comparing(Version::id);
    private static final Comparator<PresentedHead> PRESENTATION_ORDER =
            Comparator.comparing(PresentedHead::isTombstone).thenComparing(PresentedHead::representative, BY_ID);

    public static Projection of(Set<Version> heads) {
        Map<Version.PresentedState, TreeSet<Version>> groups = new LinkedHashMap<>();
        for (Version head : heads) {
            groups.computeIfAbsent(head.presentedState(), ignored -> new TreeSet<>(BY_ID))
                    .add(head);
        }
        List<PresentedHead> presented = new ArrayList<>();
        for (TreeSet<Version> members : groups.values()) {
            presented.add(new PresentedHead(members.first(), Set.copyOf(members)));
        }
        presented.sort(PRESENTATION_ORDER);
        Optional<PresentedHead> normal =
                presented.stream().filter(head -> !head.isTombstone()).findFirst();
        return new Projection(normal, List.copyOf(presented));
    }

    /** Presented heads that need a conflict artifact: everything except the normal path, ignoring tombstones when content exists. */
    public List<PresentedHead> conflicts() {
        List<PresentedHead> conflicts = new ArrayList<>();
        for (PresentedHead head : presented) {
            if (normalPath.isPresent() && head.equals(normalPath.get())) {
                continue;
            }
            conflicts.add(head);
        }
        return conflicts;
    }

    /** True when the user has nothing to decide: at most one presented state, or only tombstones. */
    public boolean isSettled() {
        long contentStates =
                presented.stream().filter(head -> !head.isTombstone()).count();
        return contentStates <= 1 && (contentStates == 0 || presented.size() == 1);
    }
}
