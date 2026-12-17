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
            if (url == cnbReleasePage) 200 to cnbRelease().toByteArray()
            else 503 to null
        }
        val seen = mutableListOf<UpdateSource>()
        val result = UpdateRepository(remote).getLatestRelease(UpdateSource.AUTO) { seen += it }
        assertNotNull(result)
        assertEquals(tag, result!!.versionTag)
        assertEquals(listOf(UpdateSource.GITHUB, UpdateSource.CNB), seen)
        assertTrue(result.apkUrl == cnbApkUrl)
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
            if (url == cnbApkUrl) 200 to apk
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
            assertEquals(listOf(UpdateSource.GITHUB, UpdateSource.CNB), seen)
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
            if (url == cnbApkUrl) 200 to smallApk()
            else 200 to "<html>Invalid proxy response</html>".toByteArray()
        }
        val dest = File.createTempFile("look4sat-manual-", ".apk")
        dest.delete()
        try {
            val seen = mutableListOf<UpdateSource>()
            val ok = UpdateRepository(remote).downloadApk(
                release, dest, UpdateSource.GITHUB, UpdateSource.CNB,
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
            assertEquals(listOf(UpdateSource.GITHUB, UpdateSource.CNB), seen)
            assertTrue(dest.exists())
            assertTrue(dest.readBytes().contentEquals(apk))
        } finally {
            dest.delete()
        }
    }

    @Test fun cnbPublicPageReturnsNotesAndVersionedApk() = runBlocking {
        val remote = FakeRemoteSource { 200 to cnbRelease().toByteArray() }
        val result = UpdateRepository(remote).getLatestRelease(UpdateSource.CNB) {}
        assertEquals(tag, result?.versionTag)
        assertEquals("Notes", result?.body)
        assertEquals(cnbApkUrl, result?.apkUrl)
        assertEquals(listOf(cnbReleasePage), remote.requests)
    }

    @Test fun cnbSkipsDraftsPrereleasesAndReleasesWithoutMatchingApk() = runBlocking {
        val payloads = listOf(
            cnbRelease(cnbEntry(draft = true)),
            cnbRelease(cnbEntry(prerelease = true)),
            cnbRelease(cnbEntry(assets = "[]")),
            cnbRelease(cnbEntry(assets = cnbAssets(path = "https://evil.test/package.apk"))),
            "<html>CNB login</html>"
        )
        for (payload in payloads) {
            val remote = FakeRemoteSource { 200 to payload.toByteArray() }
            assertNull(UpdateRepository(remote).getLatestRelease(UpdateSource.CNB) {})
        }
    }

    @Test fun cnbSkipsIncompleteNewerReleaseForFirstEligibleVersion() = runBlocking {
        val incomplete = cnbEntry(assets = "[]").replace(tag, "v4.4.8-ba7opf.20.4")
        val remote = FakeRemoteSource { 200 to cnbRelease(incomplete, cnbEntry()).toByteArray() }
        assertEquals(tag, UpdateRepository(remote).getLatestRelease(UpdateSource.CNB) {}?.versionTag)
    }

    @Test fun manualCnbDownloadUsesPinnedTagNotUntrustedMetadata() = runBlocking {
        val apk = smallApk()
        val remote = FakeRemoteSource { url -> if (url == cnbApkUrl) 200 to apk else 404 to null }
        val dest = File.createTempFile("look4sat-cnb-", ".apk")
        try {
            assertTrue(UpdateRepository(remote).downloadApk(
                release.copy(apkUrl = "https://evil.test/package.apk"), dest, UpdateSource.CNB,
                null, {}, { true }
            ))
            assertEquals(listOf(cnbApkUrl), remote.requests)
        } finally {
            dest.delete()
        }
    }

    @Test fun automaticDownloadKeepsExactVersionAndFallsBackFromCnbToGithub() = runBlocking {
        val apk = smallApk()
        val githubUrl = "https://github.com/atsunatsu/Look4Sat/releases/download/$tag/Look4Sat-${tag.removePrefix("v")}.apk"
        val remote = FakeRemoteSource { url -> if (url == githubUrl) 200 to apk else 404 to null }
        val dest = File.createTempFile("look4sat-auto-cnb-", ".apk")
        try {
            val seen = mutableListOf<UpdateSource>()
            assertTrue(UpdateRepository(remote).downloadApk(
                release, dest, UpdateSource.AUTO, UpdateSource.CNB, { seen += it }, { true }
            ))
            assertEquals(listOf(UpdateSource.CNB, UpdateSource.GITHUB), seen)
            assertEquals(listOf(cnbApkUrl, githubUrl), remote.requests)
        } finally {
            dest.delete()
        }
    }

    @Test fun removedSourcePreferencesReturnToAutomatic() {
        for (legacy in listOf("GITEE", "GHFAST", "LLKK", "MOEYY")) {
            assertEquals(UpdateSource.AUTO, UpdateSource.fromStored(legacy))
        }
        assertEquals(UpdateSource.CNB, UpdateSource.fromStored("CNB"))
        assertEquals(UpdateSource.GITHUB, UpdateSource.fromStored("GITHUB"))
    }

    @Test fun githubSuccessDoesNotNeedMirrorMetadata() = runBlocking {
        val remote = FakeRemoteSource { 200 to releasePage().toByteArray() }
        val seen = mutableListOf<UpdateSource>()
        assertEquals(tag, UpdateRepository(remote).getLatestRelease(UpdateSource.AUTO) { seen += it }?.versionTag)
        assertEquals(listOf(UpdateSource.GITHUB), seen)
    }

    private val cnbReleasePage = "https://cnb.cool/atsunatsu/Look4Sat/-/releases"
    private val cnbAssetName = "Look4Sat-${tag.removePrefix("v")}.apk"
    private val cnbPath = "/atsunatsu/Look4Sat/-/releases/download/$tag/$cnbAssetName"
    private val cnbApkUrl = "https://cnb.cool$cnbPath"

    private fun cnbAssets(path: String = cnbPath) = """[{"name":"$cnbAssetName","path":"$path"}]"""

    private fun cnbEntry(draft: Boolean = false, prerelease: Boolean = false, assets: String = cnbAssets()) =
        """{"tag_ref":"refs/tags/$tag","title":"Update","body":"Notes","is_draft":$draft,"is_prerelease":$prerelease,"assets":$assets}"""

    private fun cnbRelease(vararg entries: String): String {
        val releases = (if (entries.isEmpty()) listOf(cnbEntry()) else entries.toList()).joinToString()
        return """
            <html><script id="__NEXT_DATA__" type="application/json">
            {"props":{"pageProps":{"initialState":{"slug":{"repo":{"releases":{"list":{"data":{"releases":[$releases]}}}}}}}}}
            </script></html>
        """.trimIndent()
    }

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
