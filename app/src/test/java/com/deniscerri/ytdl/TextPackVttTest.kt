package com.deniscerri.ytdl

import com.deniscerri.ytdl.work.TextPackWorker
import org.junit.Assert.assertEquals
import org.junit.Test

class TextPackVttTest {
    @Test
    fun rollingAutoCaptionsAreDeduplicated() {
        val vtt = """
            WEBVTT
            Kind: captions

            00:00:00.000 --> 00:00:02.000 align:start position:0%
            hello<00:00:00.500><c> world</c>

            00:00:02.000 --> 00:00:02.010 align:start position:0%
            hello world

            00:00:02.010 --> 00:00:04.000 align:start position:0%
            hello world
            second<00:00:03.000><c> line</c>
        """.trimIndent()

        assertEquals(
            listOf(
                Triple("00:00:00.000", "00:00:02.000", "hello world"),
                Triple("00:00:02.010", "00:00:04.000", "second line")
            ),
            TextPackWorker.parseVtt(vtt)
        )
    }
}
