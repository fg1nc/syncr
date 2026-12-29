package io.fginc.syncr.model.reclaim;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.fginc.syncr.model.reclaim.ReclaimModel.Flaw;
import io.fginc.syncr.model.reclaim.ReclaimModel.Result;
import io.fginc.syncr.model.reclaim.ReclaimModel.Scope;
import io.fginc.syncr.model.reclaim.ReclaimModel.Step;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The storage reclamation proposed in ADR-096, in every order of steps within a few small scopes.
 * Set {@code SYNCR_RECLAIM_DEEP=1} to visit the larger scopes too, which takes about a minute and
 * 12 GB of memory.
 */
class ReclaimModelTest {

    private static final int NOBODY = -1;
    private static final int A = 0;
    private static final int ONLY_A = 0b001;
    private static final int A_AND_B = 0b011;
    private static final int A_AND_C = 0b101;
    private static final int ALL = 0b111;

    private static final Scope THREE_WRITERS = new Scope(3, 1, ALL, true, false, NOBODY);
    private static final Scope TWO_SWEEPERS = new Scope(3, 2, A_AND_B, true, false, NOBODY);
    private static final Scope RETIREMENT = new Scope(3, 2, A_AND_B, true, true, NOBODY);
    private static final Scope RETIREMENT_WITH_A_WITNESS = new Scope(3, 1, A_AND_C, true, true, NOBODY);
    private static final Scope RESTORED_BACKUP = new Scope(3, 2, ONLY_A, true, false, A);

    static List<Scope> scopes() {
        return List.of(THREE_WRITERS, TWO_SWEEPERS, RETIREMENT, RETIREMENT_WITH_A_WITNESS, RESTORED_BACKUP);
    }

    static List<Scope> largeScopes() {
        return List.of(
                new Scope(3, 1, ALL, false, false, NOBODY),
                new Scope(4, 2, A_AND_B, true, false, NOBODY),
                new Scope(3, 2, A_AND_C, true, true, NOBODY),
                new Scope(3, 2, A_AND_B, true, false, A),
                new Scope(3, 2, ONLY_A, true, true, A),
                new Scope(4, 3, ONLY_A, true, false, A));
    }

    @ParameterizedTest
    @MethodSource("scopes")
    void noOrderOfStepsLosesAVersionThatIsStillReferredTo(Scope scope) {
        assertEquals(
                Optional.empty(), new ReclaimModel(scope).explore(2_000_000).violation());
    }

    @ParameterizedTest
    @MethodSource("largeScopes")
    @EnabledIfEnvironmentVariable(named = "SYNCR_RECLAIM_DEEP", matches = "1")
    void neitherDoesOneInALargerScope(Scope scope) {
        assertEquals(
                Optional.empty(), new ReclaimModel(scope).explore(60_000_000).violation());
    }

    @Test
    void theScopesTogetherTakeEveryStepOfTheProtocol() {
        Set<Step> missing = EnumSet.complementOf(EnumSet.of(Step.AGREE, Step.COLLECT));
        for (Scope scope : scopes()) {
            missing.removeAll(new ReclaimModel(scope).explore(2_000_000).taken());
        }
        assertEquals(Set.of(), missing);
    }

    @Test
    void collectingAfterTheKnownAuthorsAgreeLosesAFirstPublication() {
        // C has published nothing, so nobody waits for it.
        Scope newcomer = new Scope(2, 0, 0b100, true, false, NOBODY);
        List<String> steps = counterexample(newcomer, Flaw.COLLECT_WHEN_KNOWN_AUTHORS_AGREE, "is current");
        assertBefore(steps, "UPLOAD C", "COLLECT");
        assertBefore(steps, "COLLECT", "LAND C");
    }

    @Test
    void collectingAfterEveryDeviceAgreesLosesACommitWrittenAfterwards() {
        List<String> steps = counterexample(TWO_SWEEPERS, Flaw.COLLECT_WHEN_ALL_AGREE, "is current");
        String author = steps.getLast().substring("LAND ".length(), "LAND A".length());
        assertBefore(steps, "AGREE " + author, "PREPARE " + author);
        assertBefore(steps, "COLLECT", "LAND " + author);
    }

    @Test
    void borrowingFromAnotherDeviceLosesACommitItsOwnerHasNotSeen() {
        List<String> steps = counterexample(TWO_SWEEPERS, Flaw.BORROW_FROM_OTHERS, "is current");
        assertTrue(steps.stream().anyMatch(step -> step.contains("borrowing from")), steps.toString());
    }

    @Test
    void borrowingFromAVersionGivenUpLosesTheNewOne() {
        counterexample(TWO_SWEEPERS, Flaw.BORROW_FROM_FREED, "is current");
    }

    @Test
    void deletingBeforeTheCheckpointIsWrittenLosesTheCurrentVersion() {
        counterexample(TWO_SWEEPERS, Flaw.DELETE_BEFORE_CHECKPOINT, "is current");
    }

    @Test
    void givingUpWithoutLookingForANewEpochReliesOnACommitThatDoesNotCount() {
        counterexample(RETIREMENT, Flaw.NO_EPOCH_CHECK, "is current");
        counterexample(RETIREMENT_WITH_A_WITNESS, Flaw.NO_EPOCH_CHECK, "is current");
    }

    @Test
    void aFenceDrawnFromMemoryCutsHistoryThatOthersReliedOn() {
        counterexample(RETIREMENT, Flaw.FENCE_FROM_OWN_VIEW, "is current");
    }

    @Test
    void aRestoredBackupReusesNamesWhenTheDeviceDoesNotCheckItsIdentity() {
        counterexample(RESTORED_BACKUP, Flaw.NO_IDENTITY_CHECK, "under one name");
    }

    private static List<String> counterexample(Scope scope, Flaw flaw, String what) {
        Result result = new ReclaimModel(scope, flaw).explore(2_000_000);
        var violation = result.violation().orElseThrow(() -> new AssertionError(flaw + " does no harm in " + scope));
        assertTrue(violation.what().contains(what), violation.toString());
        return violation.steps();
    }

    private static void assertBefore(List<String> steps, String first, String second) {
        int a = index(steps, first);
        int b = index(steps, second);
        assertTrue(a >= 0 && a < b, () -> first + " does not come before " + second + " in " + steps);
    }

    private static int index(List<String> steps, String prefix) {
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).startsWith(prefix)) return i;
        }
        return -1;
    }
}
