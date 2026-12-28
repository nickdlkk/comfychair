package sh.hnet.comfychair

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewUrlEncodingTest {
    private fun viewUrl(filename: String, subfolder: String = "", type: String = "output") =
        ComfyUIClient.viewUrl("http://192.168.1.100:8188", filename, subfolder, type)

    @Test fun filenameWithLiteralPercentDatePrefixRoundTrips() {
        val filename = "QW21-%date:yyyyMMddhhmmss%_00009_.png"
        val url = viewUrl(filename)
        assertEquals(filename, url.queryParameter("filename"))
        // The literal % must be percent-encoded, not left for the server to decode.
        assertTrue(url.encodedQuery!!.contains("filename=QW21-%25date%3AyyyyMMddhhmmss%25_00009_.png"))
    }

    @Test fun filenameWithReservedCharactersRoundTrips() {
        val filename = "my image & final #2 + draft?.png"
        val url = viewUrl(filename)
        assertEquals(filename, url.queryParameter("filename"))
        assertEquals("output", url.queryParameter("type"))
    }

    @Test fun filenameWithNonAsciiRoundTrips() {
        val filename = "生成结果_第一张.png"
        assertEquals(filename, viewUrl(filename).queryParameter("filename"))
    }

    @Test fun subfolderWithSpecialCharactersRoundTrips() {
        val subfolder = "2026/12 月 & drafts"
        val url = viewUrl("a.png", subfolder = subfolder, type = "temp")
        assertEquals("a.png", url.queryParameter("filename"))
        assertEquals(subfolder, url.queryParameter("subfolder"))
        assertEquals("temp", url.queryParameter("type"))
    }

    @Test fun plainFilenameUnchanged() {
        val url = viewUrl("ComfyChair_00001_.png")
        assertEquals(
            "http://192.168.1.100:8188/view?filename=ComfyChair_00001_.png&subfolder=&type=output",
            url.toString()
        )
    }
}
