package com.jirocap.app.engine.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptionEngineTest {

    @Test
    fun parsesStandardSrt() {
        val srt = """
            1
            00:00:02,000 --> 00:00:05,500
            Help! Is anyone there?

            2
            00:00:09,100 --> 00:00:11,400
            <i>I'm tied up in an oil drum!</i>
        """.trimIndent()
        val segs = TranscriptionEngine.parseSrt(srt, "p1")
        assertEquals(2, segs.size)
        assertEquals(2_000L, segs[0].startMs)
        assertEquals(5_500L, segs[0].endMs)
        assertEquals("Help! Is anyone there?", segs[0].originalText)
        assertEquals("I'm tied up in an oil drum!", segs[1].originalText)
    }

    @Test
    fun parsesWebVttAndDeduplicatesRollingYouTubeCaptions() {
        val vtt = """
            WEBVTT
            Kind: captions
            Language: en

            00:00:02.000 --> 00:00:04.500
            Help! Is anyone<00:00:03.100><c> there?</c>

            00:00:04.500 --> 00:00:07.000
            Help! Is anyone there?
            I'm tied up in an oil drum!
        """.trimIndent()
        val segs = TranscriptionEngine.parseSrt(vtt, "p1")
        assertEquals(2, segs.size)
        assertEquals("Help! Is anyone there?", segs[0].originalText)
        assertEquals("I'm tied up in an oil drum!", segs[1].originalText)
    }

    @Test
    fun parsesYouTubeTranscriptAndMergesBrokenFragments() {
        val yt = """
            [00:00:02] Help! Is anyone there? Help me!
            [00:01:07] A lousy repairman dared to covet 30 million
            [00:01:11] ? Think about it.
            [00:02:09] I ca
            [00:02:17] n't watch
            [00:02:19] you kill people,
            [00:02:47] so I
            [00:02:48] 'll break
            [00:02:52] your
            [00:02:53] legs
            [00:02:56] first!
        """.trimIndent()
        val segs = TranscriptionEngine.parseSrt(yt, "p1")
        assertEquals(4, segs.size)
        assertEquals("Help! Is anyone there? Help me!", segs[0].originalText)
        assertEquals("A lousy repairman dared to covet 30 million? Think about it.", segs[1].originalText)
        assertEquals("I can't watch you kill people,", segs[2].originalText)
        assertEquals("so I'll break your legs first!", segs[3].originalText)
        assertEquals(167_000L, segs[3].startMs)
        assertTrue(segs[3].endMs > segs[3].startMs)
    }

    @Test
    fun parsesBareTimestampTranscriptLines() {
        val raw = """
            00:00:09
            I'm tied up in an oil drum!
            00:00:11
            Please save me!
        """.trimIndent()
        val segs = TranscriptionEngine.parseSrt(raw, "p1")
        assertEquals(2, segs.size)
        assertEquals(9_000L, segs[0].startMs)
        assertEquals("I'm tied up in an oil drum!", segs[0].originalText)
        assertEquals(11_000L, segs[1].startMs)
        assertEquals("Please save me!", segs[1].originalText)
    }
}
