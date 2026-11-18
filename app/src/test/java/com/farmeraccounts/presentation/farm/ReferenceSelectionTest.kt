package com.farmeraccounts.presentation.farm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReferenceSelectionTest {
    @Test fun `deleted selection remains unavailable until explicitly changed`() {
        val initial = listOf("one", "two")
        assertEquals(2, ReferenceSelection.position("two", initial))
        val changed = listOf("one")
        val unavailable = ReferenceSelection.position("two", changed)
        assertEquals(2, unavailable)
        assertEquals("two", ReferenceSelection.idAt(unavailable, changed, "two"))
        assertNull(ReferenceSelection.idAt(0, changed, "two"))
    }

    @Test fun `rename or reordering keeps the selected identity`() {
        val ids = listOf("two", "one")
        assertEquals(1, ReferenceSelection.position("two", ids))
        assertEquals("two", ReferenceSelection.idAt(1, ids, "two"))
    }
}
