package com.mrtt.client

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateReleaseTest {
    @Test
    fun newerReleaseIsSelectedBeforeItsApkIsUploaded() {
        val releases = JSONArray("""
            [
              {"tag_name":"v1.8","html_url":"https://example.test/1.8",
               "assets":[{"name":"arm64-v8a.apk","browser_download_url":"https://example.test/old.apk"}]},
              {"tag_name":"v1.9","html_url":"https://example.test/1.9","assets":[]}
            ]
        """.trimIndent())
        val selected = requireNotNull(selectPublishedRelease(releases, false, arrayOf("arm64-v8a")))
        assertEquals("v1.9", selected.versionTag)
        assertEquals("https://example.test/1.9", selected.releaseUrl)
        assertNull(selected.downloadUrl)
    }

    private fun release(tag: String, notes: String = "") =
        """{"tag_name":"$tag","html_url":"https://example.test/$tag","body":${org.json.JSONObject.quote(notes)},"prerelease":false,
            "assets":[{"name":"MRTT-arm64-v8a.apk","browser_download_url":"https://example.test/$tag.apk"},
            {"name":"SHA256SUMS.txt","browser_download_url":"https://example.test/$tag.txt"}]}"""

    @Test
    fun newestBuildOfTheSameVersionIsSelected() {
        val releases = JSONArray("[${release("mrtt-2.6.1-99")},${release("mrtt-2.6.1-123")},${release("mrtt-2.6.1-122")}]")
        val selected = requireNotNull(selectPublishedRelease(releases, false, arrayOf("arm64-v8a"), "mrtt-2.6.1-122"))
        assertEquals("mrtt-2.6.1-123", selected.versionTag)
        assertEquals("https://example.test/mrtt-2.6.1-123.apk", selected.downloadUrl)
        assertEquals("https://example.test/mrtt-2.6.1-123.txt", selected.checksumUrl)
        assertEquals("сборка 123", releaseTitle(selected.versionTag))
        assertTrue(isNewerVersion("mrtt-2.6.1-122", "mrtt-2.6.1-123", false))
        assertFalse(isNewerVersion("mrtt-2.6.1-123", "mrtt-2.6.1-123", false))
        assertFalse(isNewerVersion("mrtt-2.6.1-123", "mrtt-2.6.1-99", false))
    }

    @Test
    fun serverUpdateFromASkippedBuildIsNotLost() {
        val body = "### Что изменено\n- Быстрее. Обновите и сервер.\n\n### История\n- старое"
        val releases = JSONArray("[${release("mrtt-2.6.1-124", "### Что изменено\n- Мелочи")},${release("mrtt-2.6.1-123", body)}]")
        assertTrue(requireNotNull(selectPublishedRelease(releases, false, arrayOf("arm64-v8a"), "mrtt-2.6.1-122")).serverUpdate)
        assertFalse(requireNotNull(selectPublishedRelease(releases, false, arrayOf("arm64-v8a"), "mrtt-2.6.1-123")).serverUpdate)
    }

    @Test
    fun highlightsKeepOnlyWhatChanged() {
        val body = "Сборка\n### Что изменено\n- **Меню** под [ссылкой](https://example.test)\n- Второе\n\n### Файлы\n- лишнее"
        assertEquals("• Меню под ссылкой\n• Второе", releaseHighlights(body))
    }

    @Test
    fun checksumIsTakenForTheRightFile() {
        val a = "A".repeat(64); val b = "b".repeat(64)
        val sums = "$a  one.apk\n$b  ./two.apk\nshort  three.apk\n"
        assertEquals("a".repeat(64), checksumOf(sums, "one.apk"))
        assertEquals(b, checksumOf("$b *two.apk", "two.apk"))
        assertNull(checksumOf(sums, "three.apk"))
        assertNull(checksumOf(sums, "four.apk"))
    }

    @Test
    fun filesAreKnownWithoutTheGitHubApi() {
        val found = AppReleaseInfo("mrtt-2.6.1-130", "https://example.test")
        val ready = withKnownFiles(found, arrayOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("https://github.com/Infinity2346/MRTT-V2/releases/download/mrtt-2.6.1-130/MRTT-2.6.1-arm64-v8a.apk", ready.downloadUrl)
        assertEquals("https://github.com/Infinity2346/MRTT-V2/releases/download/mrtt-2.6.1-130/SHA256SUMS.txt", ready.checksumUrl)
        assertTrue(withKnownFiles(found, arrayOf("riscv64")).downloadUrl!!.endsWith("-universal.apk"))
        assertNull(withKnownFiles(AppReleaseInfo("v3.0", "https://example.test"), arrayOf("arm64-v8a")).downloadUrl)
    }
}
