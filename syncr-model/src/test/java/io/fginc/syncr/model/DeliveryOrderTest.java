package io.fginc.syncr.model;

import static io.fginc.syncr.model.Fixtures.A;
import static io.fginc.syncr.model.Fixtures.B;
import static io.fginc.syncr.model.Fixtures.C;
import static io.fginc.syncr.model.Fixtures.NOTES;
import static io.fginc.syncr.model.Fixtures.create;
import static io.fginc.syncr.model.Fixtures.delete;
import static io.fginc.syncr.model.Fixtures.edit;
import static io.fginc.syncr.model.Fixtures.heads;
import static io.fginc.syncr.model.Fixtures.history;
import static io.fginc.syncr.model.Fixtures.ids;
import static io.fginc.syncr.model.Fixtures.resolve;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * INV-02: delivery order does not change the result, redelivery changes
 * nothing, and merging partial histories is commutative, associative and
 * idempotent. Every fixture is also checked against a from-scratch oracle.
 */
class DeliveryOrderTest {

    /** Named bounded histories from the protocol examples. */
    static Map<String, List<Version>> fixtures() {
        Map<String, List<Version>> fixtures = new java.util.LinkedHashMap<>();

        Version a1 = create("a1", A, 1, "notes from A");
        Version b1 = create("b1", B, 1, "notes from B");
        Version a2 = resolve("a2", List.of(a1, b1), A, 2, "merged");
        fixtures.put("worked conflict", List.of(a1, b1, a2));

        Version s0 = create("b1", B, 1, "draft");
        Version s1 = edit("a1", s0, A, 1, "A's take");
        Version s2 = edit("b2", s0, B, 2, "B's take");
        Version s3 = edit("a2", s2, A, 2, "A on B's take");
        Version s4 = resolve("a3", List.of(s1, s3), A, 3, "reconciled");
        fixtures.put("branch switch", List.of(s0, s1, s2, s3, s4));

        Version v1 = create("v1", A, 1, "start");
        Version e2 = edit("a2", v1, A, 2, "A edits");
        Version d1 = delete("b-del", v1, B, 1);
        Version d2 = delete("a-del", e2, A, 3);
        Version r1 = resolve("c1", List.of(d1, d2), C, 1, "C recreates");
        fixtures.put("edit delete recreate", List.of(v1, e2, d1, d2, r1));

        Version m1 = create("m1", A, 1, "one");
        Version m2 = edit("m2", m1, A, 2, "two");
        Version m3 = edit("m3", m2, A, 3, "three");
        Version m4 = edit("m4", m2, B, 1, "B from two");
        fixtures.put("missing parent chain", List.of(m1, m2, m3, m4));

        return fixtures;
    }

    @TestFactory
    Stream<DynamicTest> everyDeliveryOrderOfEachFixtureAgrees() {
        return fixtures().entrySet().stream()
                .map(entry -> DynamicTest.dynamicTest(entry.getKey(), () -> {
                    List<Version> records = entry.getValue();
                    PathHistory reference = history(records.toArray(Version[]::new));
                    Set<String> expectedHeads = heads(reference);
                    assertEquals(oracleHeads(records), expectedHeads, "implementation agrees with the oracle");

                    for (List<Version> order : permutations(records)) {
                        PathHistory history = new PathHistory(NOTES);
                        history.addAll(order);
                        assertEquals(expectedHeads, heads(history), "order " + ids(order));
                        assertEquals(reference.missingParents(), history.missingParents());

                        for (Version again : order) {
                            assertEquals(PathHistory.AddResult.DUPLICATE, history.add(again));
                        }
                        assertEquals(expectedHeads, heads(history), "redelivery is a no-op");
                    }
                }));
    }

    @TestFactory
    Stream<DynamicTest> mergeOfPartialHistoriesIsCommutativeAssociativeAndIdempotent() {
        return fixtures().entrySet().stream()
                .map(entry -> DynamicTest.dynamicTest(entry.getKey(), () -> {
                    List<Version> records = entry.getValue();
                    Set<String> expected = heads(history(records.toArray(Version[]::new)));
                    int n = records.size();
                    for (int i = 0; i <= n; i++) {
                        for (int j = i; j <= n; j++) {
                            PathHistory x = history(records.subList(0, i).toArray(Version[]::new));
                            PathHistory y = history(records.subList(i, j).toArray(Version[]::new));
                            PathHistory z = history(records.subList(j, n).toArray(Version[]::new));
                            PathHistory xy = PathHistory.merge(x, y);
                            PathHistory yx = PathHistory.merge(y, x);
                            assertEquals(heads(xy), heads(yx), "commutative");
                            assertEquals(
                                    heads(PathHistory.merge(xy, z)),
                                    heads(PathHistory.merge(x, PathHistory.merge(y, z))),
                                    "associative");
                            assertEquals(expected, heads(PathHistory.merge(xy, z)));
                            assertEquals(heads(x), heads(PathHistory.merge(x, x)), "idempotent");
                        }
                    }
                }));
    }

    @Test
    void everyPartialDeliveryAgreesWithFullAncestryTraversal() {
        for (long seed = 1; seed <= 30; seed++) {
            List<Version> order = randomHistory(seed, 20);
            Collections.shuffle(order, new Random(seed));
            PathHistory history = new PathHistory(NOTES);
            for (int i = 0; i < order.size(); i++) {
                history.add(order.get(i));
                Set<String> expected = oracleHeads(order.subList(0, i + 1));
                assertEquals(expected, heads(history), "seed " + seed + " prefix " + (i + 1));
                for (int j = 0; j < order.size(); j++) {
                    VersionId id = order.get(j).id();
                    assertEquals(j <= i && !expected.contains(id.value()), history.isSuperseded(id));
                }
            }
        }
    }

    @Test
    void randomHistoriesConvergeUnderShuffledDeliveryAndMatchTheOracle() {
        for (long seed = 1; seed <= 150; seed++) {
            List<Version> records = randomHistory(seed, 9);
            Set<String> expected = oracleHeads(records);
            Random random = new Random(seed);
            for (int shuffle = 0; shuffle < 25; shuffle++) {
                List<Version> order = new ArrayList<>(records);
                Collections.shuffle(order, random);
                PathHistory history = new PathHistory(NOTES);
                history.addAll(order);
                assertEquals(expected, heads(history), "seed " + seed + " order " + ids(order));
            }
        }
    }

    @Test
    void smallRandomHistoriesAgreeUnderEveryPermutation() {
        for (long seed = 1; seed <= 40; seed++) {
            List<Version> records = randomHistory(seed, 6);
            Set<String> expected = oracleHeads(records);
            for (List<Version> order : permutations(records)) {
                PathHistory history = new PathHistory(NOTES);
                history.addAll(order);
                assertEquals(expected, heads(history), "seed " + seed + " order " + ids(order));
            }
        }
    }

    /**
     * From-scratch definition of the heads, independent of the incremental
     * bookkeeping in {@link PathHistory}: a version is superseded when some
     * known version strictly dominates it and reaches it through known parents.
     */
    static Set<String> oracleHeads(List<Version> records) {
        Map<VersionId, Version> known = records.stream().collect(Collectors.toMap(Version::id, v -> v));
        Set<String> heads = new TreeSet<>();
        for (Version candidate : records) {
            boolean superseded = false;
            for (Version other : records) {
                if (candidate.vector().isBefore(other.vector()) && reaches(other, candidate.id(), known)) {
                    superseded = true;
                    break;
                }
            }
            if (!superseded) {
                heads.add(candidate.id().value());
            }
        }
        return heads;
    }

    private static boolean reaches(Version from, VersionId target, Map<VersionId, Version> known) {
        Set<VersionId> seen = new HashSet<>();
        List<VersionId> stack = new ArrayList<>(from.parents());
        while (!stack.isEmpty()) {
            VersionId id = stack.removeLast();
            if (!seen.add(id)) {
                continue;
            }
            if (id.equals(target)) {
                return true;
            }
            Version version = known.get(id);
            if (version != null) {
                stack.addAll(version.parents());
            }
        }
        return false;
    }

    /** Three actors editing, deleting and resolving over each other's versions; a few contents repeat. */
    static List<Version> randomHistory(long seed, int size) {
        Random random = new Random(seed);
        List<ActorId> actors = List.of(A, B, C);
        Map<ActorId, LocalAuthor> authors = new HashMap<>();
        actors.forEach(actor -> authors.put(actor, new LocalAuthor(actor)));
        List<String> pool = List.of("alpha", "beta", "gamma");
        List<Version> all = new ArrayList<>();

        ActorId first = actors.get(random.nextInt(actors.size()));
        all.add(create("r0", first, authors.get(first).reserve().sequence(), pool.get(random.nextInt(pool.size()))));
        for (int i = 1; i < size; i++) {
            ActorId actor = actors.get(random.nextInt(actors.size()));
            LocalAuthor author = authors.get(actor);
            Version p1 = all.get(random.nextInt(all.size()));
            List<Version> parents = new ArrayList<>(List.of(p1));
            if (random.nextInt(3) == 0 && all.size() > 1) {
                Version p2 = all.get(random.nextInt(all.size()));
                if (!p2.equals(p1)) {
                    parents.add(p2);
                }
            }
            for (Version parent : parents) {
                author.observe(parent.vector());
            }
            Dot dot = author.reserve();
            String id = "r" + i;
            String text = random.nextInt(4) == 0 ? null : pool.get(random.nextInt(pool.size()));
            all.add(Operations.resolve(
                    new VersionId(id), parents, dot, text == null ? null : Fixtures.bytes(text), Attributes.none()));
        }
        return all;
    }

    static <T> List<List<T>> permutations(List<T> items) {
        if (items.isEmpty()) {
            return List.of(List.of());
        }
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            List<T> rest = new ArrayList<>(items);
            T head = rest.remove(i);
            for (List<T> tail : permutations(rest)) {
                List<T> perm = new ArrayList<>();
                perm.add(head);
                perm.addAll(tail);
                out.add(perm);
            }
        }
        return out;
    }
}
