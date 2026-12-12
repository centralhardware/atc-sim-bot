package atc.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QuickInputTest {
    @Test fun levels() {
        assertEquals("FL120", quickCommand(Field.LEVEL, "120"))
        assertEquals("A50", quickCommand(Field.LEVEL, "50"))
        assertNull(quickCommand(Field.LEVEL, "5"))
    }

    @Test fun headingsAndSpeeds() {
        assertEquals("H090", quickCommand(Field.HEADING, "90"))
        assertNull(quickCommand(Field.HEADING, "400"))
        assertEquals("S210", quickCommand(Field.SPEED, "210"))
        assertNull(quickCommand(Field.SPEED, "abc"))
    }
}
