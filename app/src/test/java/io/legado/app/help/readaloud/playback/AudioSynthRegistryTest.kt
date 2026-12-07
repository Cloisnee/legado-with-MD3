package io.legado.app.help.readaloud.playback

import kotlinx.coroutines.Job
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1-11：删书/删缓存主动取消在途合成，只取消目标书，不误伤他书。
 */
class AudioSynthRegistryTest {

    @Test
    fun `cancelBook cancels only the target book and keeps others running`() {
        val first = Job()
        val second = Job()
        val other = Job()
        AudioSynthRegistry.register("bk_a", first)
        AudioSynthRegistry.register("bk_a", second)
        AudioSynthRegistry.register("bk_b", other)

        AudioSynthRegistry.cancelBook("bk_a")
        assertTrue(first.isCancelled)
        assertTrue(second.isCancelled)
        assertFalse(other.isCancelled)

        // 取消后 unregister 幂等，不抛异常
        AudioSynthRegistry.unregister("bk_a", first)
        AudioSynthRegistry.unregister("bk_a", second)

        AudioSynthRegistry.cancelBook("bk_b")
        assertTrue(other.isCancelled)
        AudioSynthRegistry.unregister("bk_b", other)
    }
}
