package com.rtbishop.look4sat.core.data.repository

import com.rtbishop.look4sat.core.domain.model.LatestRelease
import com.rtbishop.look4sat.core.domain.model.UpdateSource
import com.rtbishop.look4sat.core.domain.source.IRemoteSource
import com.rtbishop.look4sat.core.domain.source.NetworkResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class UpdateRepositoryTest {
    private val tag = "v4.4.8-ba7opf.20.3"
    private val release = LatestRelease(tag, "Update", "Notes", "unused")

    @Test fun automaticCheckFallsBackToMirrorAfterGithubError() = runBlocking {
        val remote = FakeRemoteSource { url ->
            if (url.startsWith("https://ghfast.top/")) 200 to releasePage().toByteArray()
            else 503 to null
        }
        val seen = mutableListOf<UpdateSource>()
        val result = UpdateRepository(remote).getLatestRelease(UpdateSource.AUTO) { seen += it }
        assertNotNull(result)
        assertEquals(tag, result!!.versionTag)
        assertEquals(listOf(UpdateSource.GITHUB, UpdateSource.GITEE, UpdateSource.GHFAST), seen)
        assertTrue(result.apkUrl!!.startsWith("https://ghfast.top/"))
    }

    @Test fun manualSourceDoesNotSilentlySwitchMirrors() = runBlocking {
        val remote = FakeRemoteSource { 503 to null }
        val seen = mutableListOf<UpdateSource>()
        val result = UpdateRepository(remote).getLatestRelease(UpdateSource.GITHUB) { seen += it }
        assertNull(result)
        assertEquals(listOf(UpdateSource.GITHUB), seen)
        assertEquals(1, remote.requests.size)
    }

    @Test fun automaticDownloadRetriesAfterInvalidProxyResponse() = runBlocking {
        val apk = smallApk()
        val remote = FakeRemoteSource { url ->
            if (url.startsWith("https://ghfast.top/")) 200 to apk
            else 200 to "<html>Proxy error</html>".toByteArray()
        }
        val dest = File.createTempFile("look4sat-update-", ".apk")
        try {
            val seen = mutableListOf<UpdateSource>()
            val ok = UpdateRepository(remote).downloadApk(
                release, dest, UpdateSource.AUTO, UpdateSource.GITHUB,
                { seen += it }, { true }
            )
            assertTrue(ok)
            assertEquals(listOf(UpdateSource.GITHUB, UpdateSource.GITEE, UpdateSource.GHFAST), seen)
            assertTrue(dest.readBytes().contentEquals(apk))
            assertFalse(File(dest.parentFile, "${dest.nameWithoutExtension}.download.apk").exists())
        } finally {
            dest.delete()
        }
    }

    @Test fun rejectedCandidateNeverBecomesAnInstallableApk() = runBlocking {
        val remote = FakeRemoteSource { 200 to smallApk() }
        val dest = File.createTempFile("look4sat-rejected-", ".apk")
        dest.delete()
        try {
            val ok = UpdateRepository(remote).downloadApk(
                release, dest, UpdateSource.GITHUB, null, {}, { false }
            )
            assertFalse(ok)
            assertFalse(dest.exists())
            assertFalse(File(dest.parentFile, "${dest.nameWithoutExtension}.download.apk").exists())
            assertEquals(1, remote.requests.size)
        } finally {
            dest.delete()
        }
    }


    @Test fun manuallySelectedDownloadNeverFallsBackToAnotherProvider() = runBlocking {
        val remote = FakeRemoteSource { url ->
            if (url.startsWith("https://ghfast.top/")) 200 to smallApk()
            else 200 to "<html>Invalid proxy response</html>".toByteArray()
        }
        val dest = File.createTempFile("look4sat-manual-", ".apk")
        dest.delete()
        try {
            val seen = mutableListOf<UpdateSource>()
            val ok = UpdateRepository(remote).downloadApk(
                release, dest, UpdateSource.GITHUB, UpdateSource.GHFAST,
                { seen += it }, { true }
            )
            assertFalse(ok)
            assertEquals(listOf(UpdateSource.GITHUB), seen)
            assertEquals(1, remote.requests.size)
            assertFalse(dest.exists())
        } finally {
            dest.delete()
        }
    }

    @Test fun automaticDownloadAlsoRetriesWhenApkVerifierRejectsSource() = runBlocking {
        val apk = smallApk()
        val remote = FakeRemoteSource { 200 to apk }
        val dest = File.createTempFile("look4sat-verification-", ".apk")
        dest.delete()
        try {
            var attempts = 0
            val seen = mutableListOf<UpdateSource>()
            val ok = UpdateRepository(remote).downloadApk(
                release, dest, UpdateSource.AUTO, UpdateSource.GITHUB,
                { seen += it },
                {
                    attempts++
                    attempts == 2
                }
            )
            assertTrue(ok)
            assertEquals(2, attempts)
            assertEquals(listOf(UpdateSource.GITHUB, UpdateSource.GITEE, UpdateSource.GHFAST), seen)
            assertTrue(dest.exists())
            assertTrue(dest.readBytes().contentEquals(apk))
        } finally {
            dest.delete()
        }
    }

    @Test fun giteeReturnsVersionAndNotesWithVersionedApk() = runBlocking {
        val remote = FakeRemoteSource { url ->
            if (url == giteeApiUrl) {
                200 to giteeRelease().toByteArray()
            } else 503 to null
        }
        val seen = mutableListOf<UpdateSource>()
        val result = UpdateRepository(remote).getLatestRelease(UpdateSource.AUTO) { seen += it }
        assertEquals(listOf(UpdateSource.GITHUB, UpdateSource.GITEE), seen)
        assertEquals(tag, result?.versionTag)
        assertEquals("Notes", result?.body)
        assertEquals(giteeApkUrl, result?.apkUrl)
    }

    @Test fun giteeWithoutApkOrWithPrereleaseIsNotAnUpdate() = runBlocking {
        for (json in listOf(giteeRelease().replace(".apk", ".zip"), giteeRelease().replace("\"prerelease\":false", "\"prerelease\":true"))) {
            val remote = FakeRemoteSource { 200 to json.toByteArray() }
            assertNull(UpdateRepository(remote).getLatestRelease(UpdateSource.GITEE) {})
        }
    }

    @Test fun emptyGiteeLatestReleaseIsNotAnUpdate() = runBlocking {
        val remote = FakeRemoteSource { 200 to "null".toByteArray() }
        assertNull(UpdateRepository(remote).getLatestRelease(UpdateSource.GITEE) {})
    }

    @Test fun manualGiteeDownloadUsesApiReturnedAssetUrl() = runBlocking {
        val apk = smallApk()
        val remote = FakeRemoteSource { url ->
            when (url) {
                giteeApiUrl -> 200 to giteeRelease().toByteArray()
                giteeApkUrl -> 200 to apk
                else -> 404 to null
            }
        }
        val dest = File.createTempFile("look4sat-gitee-", ".apk")
        try {
            assertTrue(UpdateRepository(remote).downloadApk(release, dest, UpdateSource.GITEE, null, {}, { true }))
            assertEquals(listOf(giteeApiUrl, giteeApkUrl), remote.requests)
            assertTrue(dest.readBytes().contentEquals(apk))
        } finally {
            dest.delete()
        }
    }

    @Test fun giteeRejectsNonHttpsOrForeignAssetUrls() = runBlocking {
        for (url in listOf("http://gitee.com/file.apk", "https://gitee.com.evil.test/file.apk", "https://example.com/file.apk")) {
            val remote = FakeRemoteSource { 200 to giteeRelease(url).toByteArray() }
            assertNull(UpdateRepository(remote).getLatestRelease(UpdateSource.GITEE) {})
        }
    }

    @Test fun automaticDownloadFallsBackToApiReturnedGiteeAsset() = runBlocking {
        val apk = smallApk()
        val githubUrl = "https://github.com/atsunatsu/Look4Sat/releases/download/$tag/Look4Sat-${tag.removePrefix("v")}.apk"
        val remote = FakeRemoteSource { url ->
            when (url) {
                githubUrl -> 200 to "<html>Proxy error</html>".toByteArray()
                giteeApiUrl -> 200 to giteeRelease().toByteArray()
                giteeApkUrl -> 200 to apk
                else -> 503 to null
            }
        }
        val dest = File.createTempFile("look4sat-auto-gitee-", ".apk")
        try {
            val seen = mutableListOf<UpdateSource>()
            val ok = UpdateRepository(remote).downloadApk(
                release, dest, UpdateSource.AUTO, UpdateSource.GITHUB,
                { seen += it }, { true }
            )
            assertTrue(ok)
            assertEquals(listOf(UpdateSource.GITHUB, UpdateSource.GITEE), seen)
            assertEquals(listOf(githubUrl, giteeApiUrl, giteeApkUrl), remote.requests)
            assertTrue(dest.readBytes().contentEquals(apk))
        } finally {
            dest.delete()
        }
    }

    private val giteeApiUrl = "https://gitee.com/api/v5/repos/atsunatsu/Look4Sat/releases/latest"
    private val giteeApkUrl = "https://gitee.com/atsunatsu/Look4Sat/releases/download/$tag/Look4Sat-${tag.removePrefix("v")}.apk"
    private fun giteeRelease(url: String = giteeApkUrl) = """{"tag_name":"$tag","name":"Update","body":"Notes","prerelease":false,"assets":[{"name":"Look4Sat-${tag.removePrefix("v")}.apk","browser_download_url":"$url"}]}"""

    private fun releasePage() = """
        <html><head><meta property="og:url" content="https://github.com/atsunatsu/Look4Sat/releases/tag/$tag">
        <title>Release $tag</title></head><body></body></html>
    """.trimIndent()

    private fun smallApk(): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            listOf("AndroidManifest.xml", "classes.dex").forEach { name ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(byteArrayOf(1, 2, 3))
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private class FakeRemoteSource(
        private val respond: (String) -> Pair<Int, ByteArray?>
    ) : IRemoteSource {
        val requests = mutableListOf<String>()
        override suspend fun getNetworkStream(url: String): NetworkResult = getNetworkStream(url, 0)
        override suspend fun getNetworkStream(url: String, timeoutMs: Long): NetworkResult {
            requests += url
            val (code, data) = respond(url)
            return NetworkResult(code, data?.let { ByteArrayInputStream(it) })
        }
        override suspend fun getFileStream(uri: String): InputStream? = null
        override suspend fun getAmSatCatalog(): String? = null
        override suspend fun getAmSatReports(hours: Int, limit: Int): String? = null
        override suspend fun submitAmSatReport(payloadJson: String): Pair<Int, String>? = null
    }
}
