package com.browserrelay.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Date conversions are the part of a migration that silently corrupts data:
 * a Fenix millisecond visit read as a desktop microsecond visit shows up in
 * 1601, and a Chrome epoch timestamp read as Unix lands in the future.
 */
class DateConversionTest {

    private val unixMillis = 1_700_000_000_000L
    private val unixMicros = unixMillis * 1000L
    private val chromeMicros = unixMicros + 11_644_473_600_000_000L

    @Test
    fun fenixMillisecondsBecomeUnixMicros() {
        assertEquals(unixMicros, CrossEngineConverter.geckoRawToUnixMicros(unixMillis, true))
    }

    @Test
    fun desktopMicrosecondsStayUnixMicros() {
        assertEquals(unixMicros, CrossEngineConverter.geckoRawToUnixMicros(unixMicros, false))
    }

    @Test
    fun unixSecondsBecomeMicros() {
        assertEquals(unixMicros, CrossEngineConverter.geckoRawToUnixMicros(unixMillis / 1000, false))
    }

    @Test
    fun chromeMicrosBecomeUnixMicros() {
        assertEquals(unixMicros, CrossEngineConverter.chromeToUnixMicros(chromeMicros))
    }

    @Test
    fun chromeMillisecondsBecomeUnixMicros() {
        assertEquals(unixMicros, CrossEngineConverter.chromeToUnixMicros(chromeMicros / 1000))
    }

    @Test
    fun unixMicrosBecomeChromeMicros() {
        assertEquals(chromeMicros, CrossEngineConverter.unixToChromeMicros(unixMicros))
    }

    @Test
    fun zeroAndNegativeStayZero() {
        assertEquals(0L, CrossEngineConverter.geckoRawToUnixMicros(0, true))
        assertEquals(0L, CrossEngineConverter.chromeToUnixMicros(-1))
        assertEquals(0L, CrossEngineConverter.unixToChromeMicros(0))
    }
}
