package sh.hnet.comfychair

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sh.hnet.comfychair.ui.components.generation.DraggedImages

class DraggedImagesTest {
    @Test
    fun acceptsImagesAndText() {
        assertTrue(DraggedImages.accepts(listOf("image/png")))
        assertTrue(DraggedImages.accepts(listOf("text/uri-list")))
        assertTrue(DraggedImages.accepts(listOf("text/plain")))
        assertFalse(DraggedImages.accepts(listOf("video/mp4")))
        assertFalse(DraggedImages.accepts(emptyList()))
    }

    @Test
    fun parsesUriList() {
        val text = "# comment\r\ncontent://media/external/images/media/1\r\n\r\nhttps://example.com/a.jpg\n"
        assertEquals(
            listOf("content://media/external/images/media/1", "https://example.com/a.jpg"),
            DraggedImages.parseUriList(text)
        )
        assertEquals(emptyList<String>(), DraggedImages.parseUriList(null))
    }

    @Test
    fun onlyLocalUrisAreReadable() {
        assertTrue(DraggedImages.isReadableUri("content://media/1"))
        assertTrue(DraggedImages.isReadableUri("file:///sdcard/a.png"))
        assertFalse(DraggedImages.isReadableUri("https://example.com/a.jpg"))
        assertFalse(DraggedImages.isReadableUri("just some text"))
    }

    @Test
    fun dedupesKeepingOrder() {
        assertEquals(
            listOf("content://a", "content://b"),
            DraggedImages.dedupe(listOf("content://a", "content://b", "content://a"))
        )
    }

    @Test
    fun allocatesReplacePlusAppend() {
        assertEquals(3 to 0, DraggedImages.allocate(3, replaceSlot = true, appendCapacity = 2))
        assertEquals(3 to 2, DraggedImages.allocate(5, replaceSlot = true, appendCapacity = 2))
        assertEquals(2 to 1, DraggedImages.allocate(3, replaceSlot = false, appendCapacity = 2))
        assertEquals(0 to 2, DraggedImages.allocate(2, replaceSlot = false, appendCapacity = 0))
        assertEquals(1 to 0, DraggedImages.allocate(1, replaceSlot = true, appendCapacity = 0))
    }
}
