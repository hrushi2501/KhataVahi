package com.farmeraccounts.data.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FarmRebaseEligibilityTest {
    @Test fun emptyOperationsNeverLookReady() {
        val blockers = FarmRebaseEligibility.blockers(FarmRebaseEligibilityFacts(emptyList(),true,false))
        assertTrue(blockers.any { it.contains("No pending local bill operations") })
    }

    @Test fun crossEntityGroupAndUncertainAttemptAreExplicitBlockers() {
        val blockers = FarmRebaseEligibility.blockers(FarmRebaseEligibilityFacts(listOf("op-1"),false,true))
        assertTrue(blockers.any { it.contains("outside this bill") })
        assertTrue(blockers.any { it.contains("confirm its receipt") })
        assertFalse(blockers.isEmpty())
    }

    @Test fun completeCertainBillScopedGroupIsEligibleForExplicitConfirmation() {
        val blockers = FarmRebaseEligibility.blockers(FarmRebaseEligibilityFacts(listOf("op-1"),true,false))
        assertTrue(blockers.isEmpty())
    }
}
