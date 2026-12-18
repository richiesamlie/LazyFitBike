package com.fitness.zwiftbike.wear

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WatchGithubUpdaterTest {

    @Test
    fun validatesAllowedHttpsGithubHostsOnly() {
        assertTrue(WatchGithubUpdater.isAllowedGithubDownloadUrl("https://api.github.com/repos/richiesamlie/LazyFitBike/releases/latest"))
        assertTrue(WatchGithubUpdater.isAllowedGithubDownloadUrl("https://github.com/richiesamlie/LazyFitBike/releases/download/v1.0.0/LazyFitBike-watch.apk"))
        assertTrue(WatchGithubUpdater.isAllowedGithubDownloadUrl("https://objects.githubusercontent.com/some/asset.apk"))

        assertFalse(WatchGithubUpdater.isAllowedGithubDownloadUrl("http://github.com/richiesamlie/LazyFitBike/a.apk"))
        assertFalse(WatchGithubUpdater.isAllowedGithubDownloadUrl("https://evil.example.com/LazyFitBike-watch.apk"))
        assertFalse(WatchGithubUpdater.isAllowedGithubDownloadUrl("https://github.com.evil.example/a.apk"))
    }

    @Test
    fun validatesApkZipHeaderAndMinimumSize() {
        val tempDir = Files.createTempDirectory("watch-ota-test").toFile()
        try {
            val tinyFile = File(tempDir, "tiny.apk").apply {
                writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
            }
            assertFalse("Files under 100KB should be rejected", WatchGithubUpdater.hasValidApkZipHeader(tinyFile))

            val badMagicFile = File(tempDir, "badmagic.apk").apply {
                writeBytes(ByteArray(120_000) { 0x41 })
            }
            assertFalse("Non-ZIP header should be rejected", WatchGithubUpdater.hasValidApkZipHeader(badMagicFile))

            val validApkFile = File(tempDir, "valid.apk").apply {
                val data = ByteArray(120_000)
                data[0] = 0x50
                data[1] = 0x4B
                data[2] = 0x03
                data[3] = 0x04
                writeBytes(data)
            }
            assertTrue(WatchGithubUpdater.hasValidApkZipHeader(validApkFile))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
