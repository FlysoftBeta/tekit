package app.tekit.ui

import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListPlanEntry
import app.tekit.protocol.AppListVersion
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppListUpdateStateTest {
    private val request = AppListUpdateState.Planning(generation = 7)
    private val review = AppListUpdateState.Review(
        plan = AppListPlan(
            synced = 1,
            entries = listOf(
                AppListPlanEntry(
                    packageName = "com.example.one",
                    change = AppListChange.INSERT,
                    name = "One",
                    current = null,
                    incoming = AppListVersion("1.0", 1),
                    fields = emptyList(),
                ),
            ),
        ),
        request = request,
    )

    @Test
    fun `disconnect or replacement expires a fetch and its review`() {
        for (state in listOf(request, review)) {
            assertSame(state, state.expirePlan(generation = 7))
            assertTrue(state.acceptsPlan(request, generation = 7))
            for (generation in listOf(null, 8L)) {
                assertSame(AppListUpdateState.PlanExpired, state.expirePlan(generation))
                assertFalse(state.acceptsPlan(request, generation))
            }
        }
    }

    @Test
    fun `an expired or superseded request cannot change the current review`() {
        assertFalse(AppListUpdateState.PlanExpired.acceptsPlan(request, generation = 7))
        val replacement = AppListUpdateState.Planning(generation = 8)
        val currentReview = review.copy(request = replacement)
        assertFalse(replacement.acceptsPlan(request, generation = 8))
        assertFalse(currentReview.acceptsPlan(request, generation = 8))
        assertTrue(currentReview.acceptsPlan(replacement, generation = 8))

        val repeatedReview = review.copy(request = AppListUpdateState.Planning(generation = 7))
        assertFalse(repeatedReview.acceptsPlan(request, generation = 7))
    }

    @Test
    fun `a dispatched apply continues to report its result after disconnect`() {
        val applying = AppListUpdateState.Applying
        assertSame(applying, applying.expirePlan(generation = null))
    }
}
