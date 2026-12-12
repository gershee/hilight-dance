package com.hilight.studio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogTest {

    @Test
    fun `ring buffer keeps only the last 300 entries in order`() {
        val buf = LogRingBuffer(300)
        for (i in 1..400) {
            buf.append('I', "HiLightMusic", "line $i", timestampMs = 1_700_000_000_000L + i)
        }
        val lines = buf.lines()
        assertEquals(300, lines.size)
        assertTrue(lines.first().endsWith("I/HiLightMusic: line 101"))
        assertTrue(lines.last().endsWith("I/HiLightMusic: line 400"))
    }

    @Test
    fun `empty dump prints placeholder and optional header`() {
        val buf = LogRingBuffer(10)
        assertEquals("(no log entries yet)", buf.dump())
        assertEquals("Header\n(no log entries yet)", buf.dump("Header"))
    }

    @Test
    fun `messages and throwables are sanitized and length bounded`() {
        val buf = LogRingBuffer(10)
        val longMsg = "hello\nworld\t" + "x".repeat(400)
        buf.append(
            level = 'W',
            tag = "HiLight\nShizuku",
            message = longMsg,
            throwable = IllegalStateException("binder\ndied"),
            timestampMs = 1_700_000_000_000L,
        )
        val line = buf.lines().single()
        assertFalse(line.contains('\n'))
        assertFalse(line.contains('\t'))
        assertTrue(line.contains("W/HiLight Shizuku: hello world "))
        assertTrue(line.endsWith("(IllegalStateException: binder died)"))
        assertTrue(line.length < 480)
    }

    @Test
    fun `AppLog safely records on JVM even when android Log throws`() {
        AppLog.buffer.clear()
        AppLog.i("HiLightMusic", "session started")
        AppLog.w("HiLightShizuku", "manager died", RuntimeException("dead"))
        val dumped = AppLog.dump("1.0.19-dance.5", 26, 37, "Pixel 11 Pro")
        assertTrue(dumped.startsWith("HiLight Dance 1.0.19-dance.5 (26) · SDK 37 · Pixel 11 Pro"))
        assertTrue(dumped.contains("I/HiLightMusic: session started"))
        assertTrue(dumped.contains("W/HiLightShizuku: manager died (RuntimeException: dead)"))
    }
}
