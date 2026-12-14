package com.jirocap.app.engine.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleCueSplitterTest {

    private val longBurmeseNarration =
        "အဲဒီအချိန်မှာပဲ မင်းသားက အခန်းထဲကို ချက်ချင်းပြေးဝင်လာပြီး ကြမ်းပြင်ပေါ်မှာ လဲကျနေတဲ့ သူ့သူငယ်ချင်းကို တွဲထူလိုက်ပါတယ်။ " +
            "တံခါးအပြင်ဘက်ကနေ ရန်သူတွေရဲ့ ခြေသံတွေ နီးကပ်လာတာကို ကြားလိုက်ရတော့ သူတို့နှစ်ယောက်စလုံး ပြတင်းပေါက်ဘက်ကို အမြန်ဆုံး ထွက်ပြေးဖို့ ဆုံးဖြတ်လိုက်ကြပါတယ်။"

    @Test
    fun longBurmeseCueSplitsContiguouslyAcrossExactTtsWindow() {
        val parent = TimedSubtitleCue(
            startUs = 2_000_000L,
            endUs = 12_000_000L,
            text = longBurmeseNarration
        )
        val split16x9 = SubtitleCueSplitter.splitCueForMaxTwoLines(
            cue = parent,
            frameW = 1280,
            frameH = 720,
            fontSizeSp = 20f
        )

        assertTrue("Expected multiple <= 2-line cues on 16:9, got ${split16x9.size}", split16x9.size >= 2)
        assertEquals(parent.startUs, split16x9.first().startUs)
        assertEquals(parent.endUs, split16x9.last().endUs)

        for (i in split16x9.indices) {
            val c = split16x9[i]
            assertTrue("Cue duration must be positive", c.endUs > c.startUs)
            assertTrue("Cue text must not be blank", c.text.isNotBlank())
            if (i > 0) {
                assertEquals("Sub-cues must be contiguous without gaps", split16x9[i - 1].endUs, c.startUs)
            }
        }
    }

    @Test
    fun portrait9x16UsesTighterChunksThanLandscape16x9() {
        val parent = TimedSubtitleCue(
            startUs = 0L,
            endUs = 10_000_000L,
            text = longBurmeseNarration
        )
        val landscape = SubtitleCueSplitter.splitCueForMaxTwoLines(parent, frameW = 1280, frameH = 720, fontSizeSp = 20f)
        val portrait = SubtitleCueSplitter.splitCueForMaxTwoLines(parent, frameW = 720, frameH = 1280, fontSizeSp = 20f)

        assertTrue(
            "9:16 portrait (${portrait.size}) should split into more compact chunks than 16:9 landscape (${landscape.size})",
            portrait.size > landscape.size
        )
        val maxPortraitLen = portrait.maxOf { it.text.length }
        val maxLandscapeLen = landscape.maxOf { it.text.length }
        assertTrue(
            "9:16 chunk length ($maxPortraitLen) should be tighter than 16:9 ($maxLandscapeLen)",
            maxPortraitLen < maxLandscapeLen
        )
    }

    @Test
    fun neverOrphansMyanmarCombiningMarksOrAsatAtChunkStart() {
        val noSpaceBurmese =
            "ကျောင်းသားတွေအားလုံးတစ်ယောက်ချင်းစီအလှည့်ကျထွက်လာကြပြီးဆရာကြီးပြောတဲ့စကားတွေကိုဂရုတစိုက်နားထောင်နေကြပါတယ်။" +
                "အဲဒီနောက်မှာတော့သူတို့အားလုံးစုပေါင်းပြီးပြိုင်ပွဲအတွက်ပြင်ဆင်မှုတွေစတင်လုပ်ဆောင်ကြပါတော့တယ်။"
        val chunks = SubtitleCueSplitter.splitTextIntoChunks(noSpaceBurmese, maxUnits = 24)

        assertTrue("Should split long spaceless Burmese text", chunks.size >= 3)
        for (chunk in chunks) {
            val first = chunk.first().code
            // Must never start with a Myanmar combining mark, dependent vowel, virama (1039), or asat (103A)
            assertFalse("Chunk must not start with Myanmar dependent mark: $chunk", first in 0x102B..0x103E)
            assertFalse("Chunk must not start with Burmese punctuation: $chunk", chunk.startsWith("။") || chunk.startsWith("၊"))
        }
    }

    @Test
    fun previewTwoLineSampleRespectsAspectRatio() {
        val sample9x16 = SubtitleCueSplitter.previewTwoLineSample(longBurmeseNarration, aspectRatio = 9f / 16f, fontSizeSp = 20f)
        val sample16x9 = SubtitleCueSplitter.previewTwoLineSample(longBurmeseNarration, aspectRatio = 16f / 9f, fontSizeSp = 20f)

        assertTrue(sample9x16.isNotBlank())
        assertTrue(sample16x9.isNotBlank())
        assertTrue("9:16 preview sample should be shorter than 16:9", sample9x16.length < sample16x9.length)
        assertTrue("16:9 preview sample should be shorter than full paragraph", sample16x9.length < longBurmeseNarration.length)
    }
}
