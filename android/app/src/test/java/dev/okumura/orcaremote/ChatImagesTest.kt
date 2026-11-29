package dev.okumura.orcaremote

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatImagesTest {
    @Test
    fun wideImageIsSampledToCoverTheBubbleWidth() {
        assertEquals(4, sampleSize(4000, 1000, 1000, 680))
        assertEquals(2, sampleSize(3999, 1000, 1000, 680))
    }

    @Test
    fun tallImageIsSampledToCoverTheMaximumHeight() {
        // Displayed 680px high, so the 2400px screenshot is decoded at 1200px rather than 600px.
        assertEquals(2, sampleSize(1080, 2400, 1000, 680))
        assertEquals(8, sampleSize(1000, 10000, 1000, 680))
    }

    @Test
    fun smallImageIsNotSampled() {
        assertEquals(1, sampleSize(400, 300, 1000, 680))
        assertEquals(1, sampleSize(1999, 1359, 1000, 680))
    }

    @Test
    fun emptyBoxDoesNotLoopForever() {
        assertEquals(4096, sampleSize(4096, 10, 0, 0))
    }

    @Test
    fun cacheBudgetIsAnEighthOfTheHeap() {
        assertEquals(32 * 1024 * 1024, imageCacheBytes(256L * 1024 * 1024))
        assertEquals(Int.MAX_VALUE, imageCacheBytes(Long.MAX_VALUE))
    }

    @Test
    fun cacheKeyIsTheImageIdAloneSoRefreshesReuseIt() {
        assertEquals("a1b2", imageCacheKey(ChatImageRef("a1b2", "thumb.png", "サムネイル")))
        assertEquals(imageCacheKey(ChatImageRef("a1b2", "thumb.png", null)), imageCacheKey(ChatImageRef("a1b2", "改名.png", "別")))
    }
}
