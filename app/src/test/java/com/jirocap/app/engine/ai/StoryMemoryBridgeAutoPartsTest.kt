package com.jirocap.app.engine.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoryMemoryBridgeAutoPartsTest {

    @Test
    fun tracksCompletedTenMinutePartsAndResumesNextPendingPart() {
        val movieDurationMs = 8_579_000L // 143 mins -> 15 ten-minute parts
        assertEquals(15, StoryMemoryBridge.computePartCount(movieDurationMs))

        var ctx = "{}"
        assertTrue(StoryMemoryBridge.readCompletedParts(ctx).isEmpty())
        assertEquals(0, StoryMemoryBridge.nextPendingPartIndex(movieDurationMs, emptySet()))

        ctx = StoryMemoryBridge.markPartCompleted(ctx, 0)
        ctx = StoryMemoryBridge.withTailSaved(ctx, "သူတို့ အခန်းထဲ ဝင်သွားကြပါတယ်။", "MovieA", "Part 1 (0-10m)")
        ctx = StoryMemoryBridge.markPartCompleted(ctx, 1)
        ctx = StoryMemoryBridge.withStoryContextPreservingMeta(ctx, "{\"summary\":\"hero escapes\"}")

        val done = StoryMemoryBridge.readCompletedParts(ctx)
        assertEquals(setOf(0, 1), done)
        assertEquals(2, StoryMemoryBridge.nextPendingPartIndex(movieDurationMs, done))
        assertEquals("သူတို့ အခန်းထဲ ဝင်သွားကြပါတယ်။", StoryMemoryBridge.readPriorTailText(ctx))
        assertEquals("{\"summary\":\"hero escapes\"}", StoryMemoryBridge.readPlainStoryContext(ctx))

        val cleared = StoryMemoryBridge.clearCompletedParts(ctx)
        assertTrue(StoryMemoryBridge.readCompletedParts(cleared).isEmpty())
        assertEquals("သူတို့ အခန်းထဲ ဝင်သွားကြပါတယ်။", StoryMemoryBridge.readPriorTailText(cleared))
    }

    @Test
    fun nextPendingPartReturnsNullWhenAllPartsComplete() {
        val durMs = 1_500_000L // 25 mins -> 3 parts
        assertEquals(3, StoryMemoryBridge.computePartCount(durMs))
        assertNull(StoryMemoryBridge.nextPendingPartIndex(durMs, setOf(0, 1, 2)))
    }
}
