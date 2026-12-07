package com.appx.syncmedia

import org.junit.Test

import org.junit.Assert.*

/**
 * Example local unit test, which will execute on the development machine (host).
 *
 * See [testing documentation](http://d.android.com/tools/testing).
 */
class ExampleUnitTest {
    @Test
    fun addition_isCorrect() {
        assertEquals(4, 2 + 2)
    }

    private val syncer = FileSyncer()

    @Test
    fun sameSizeAndUnknownMtime_isUpToDate() {
        assertFalse(syncer.differs(100, 0, 100, 1_700_000_000_000))
        assertFalse(syncer.differs(100, 0, 100, 0))
    }

    @Test
    fun sizeMismatch_needsCopy() {
        assertTrue(syncer.differs(100, 0, 101, 0))
    }

    @Test
    fun mtimeWithinTolerance_isUpToDate() {
        assertFalse(syncer.differs(100, 1_700_000_000_000, 100, 1_700_000_001_500))
    }

    @Test
    fun mtimeBeyondTolerance_needsCopy() {
        assertTrue(syncer.differs(100, 1_700_000_000_000, 100, 1_700_000_003_000))
    }
}