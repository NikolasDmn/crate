package crate.core

import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppReleaseTest {
    private fun read(text: String) = AppRelease.read(json.parseToJsonElement(text).jsonObject)

    @Test fun `finds the build number and the app among the files`() {
        val home = "https://github.com/o/r/releases/download/android-test"
        val release = read("""{"name":"Android test build 36","assets":[{"browser_download_url":"$home/01.png"},{"browser_download_url":"$home/crate.apk"}]}""")
        assertEquals(AppRelease(36, "$home/crate.apk"), release)
    }

    @Test fun `a release that is not finished is none`() {
        assertNull(read("""{"name":"Android test build 36","assets":[]}"""))
        assertNull(read("""{"name":"Something","assets":[{"browser_download_url":"https://github.com/a.apk"}]}"""))
        assertNull(read("""{"name":"Android test build 36","assets":[{"browser_download_url":"https://example.com/a.apk"}]}"""))
    }
}
