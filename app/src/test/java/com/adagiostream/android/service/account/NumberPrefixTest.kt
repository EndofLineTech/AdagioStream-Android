package com.adagiostream.android.service.account

import org.junit.Assert.assertEquals
import org.junit.Test

/** parity-3c9: a "." is a separator only when no digit follows it. */
class NumberPrefixTest {
    @Test
    fun `decimal numbers stay whole`() = assertEquals("24.7 News", stripNumberPrefix("24.7 News"))

    @Test
    fun `dot pipe and dash separators strip`() {
        assertEquals("Rock", stripNumberPrefix("101. Rock"))
        assertEquals("Jazz", stripNumberPrefix("12 | Jazz"))
        assertEquals("Talk", stripNumberPrefix("5- Talk"))
        assertEquals("Pop", stripNumberPrefix("7: Pop"))
    }
}
