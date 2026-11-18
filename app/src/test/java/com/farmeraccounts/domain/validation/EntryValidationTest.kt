package com.farmeraccounts.domain.validation

import com.farmeraccounts.domain.model.Customer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class EntryValidationTest {
    @Test fun `names use code point bounds and never discard legacy text`() {
        val old = Customer("a", "ક".repeat(121))
        EntryValidation.customer(old, old)
        assertThrows(IllegalArgumentException::class.java) { EntryValidation.customer(old) }
        EntryValidation.customer(Customer("b", "કિરણ પટેલ", phone = "+91 (૯૮૭૬૫) ૪૩૨૧૦"))
        assertThrows(IllegalArgumentException::class.java) { EntryValidation.customer(Customer("c", "  ")) }
    }

    @Test fun `reason must be present bounded and not contain controls`() {
        assertEquals("Wrong date", EntryValidation.reason(" Wrong date "))
        for (reason in listOf(null, " ", "x".repeat(501), "bad\u0000reason")) {
            assertThrows(IllegalArgumentException::class.java) { EntryValidation.reason(reason) }
        }
    }

    @Test fun `notes permit newlines but names reject control characters`() {
        EntryValidation.notes("line one\nline two\tnote")
        assertThrows(IllegalArgumentException::class.java) { EntryValidation.customer(Customer("a", "A\nB")) }
        assertThrows(IllegalArgumentException::class.java) { EntryValidation.notes("x".repeat(2_001)) }
    }
}
