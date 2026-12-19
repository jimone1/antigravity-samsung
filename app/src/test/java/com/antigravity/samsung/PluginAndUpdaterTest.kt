package com.antigravity.samsung

import com.antigravity.samsung.runtime.CustomToolArg
import com.antigravity.samsung.runtime.PluginStore
import com.antigravity.samsung.runtime.SelfUpdater
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PluginAndUpdaterTest {

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    @Test
    fun renderCommandTemplateQuotesInjectionPayloadAndValidatesArgs() {
        val argsSpec = listOf(
            CustomToolArg(name = "pkg", description = "Package name", required = true),
            CustomToolArg(name = "flag", description = "Optional flag", required = false)
        )
        val rendered = PluginStore.renderCommandTemplate(
            template = "pm list packages {{pkg}} {{flag}}",
            argSpecs = argsSpec,
            args = JSONObject().put("pkg", "foo'; rm -rf /"),
            shellQuote = ::shellQuote
        )
        assertEquals("pm list packages 'foo'\\''" + "; rm -rf /' ''", rendered)

        // Missing required argument must throw
        try {
            PluginStore.renderCommandTemplate(
                template = "pm list packages {{pkg}}",
                argSpecs = listOf(CustomToolArg(name = "pkg", description = "Package", required = true)),
                args = JSONObject(),
                shellQuote = ::shellQuote
            )
            fail("Expected IllegalArgumentException for missing required arg")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // Invalid argument name must throw
        try {
            PluginStore.renderCommandTemplate(
                template = "echo {{bad-name}}",
                argSpecs = listOf(CustomToolArg(name = "bad-name", description = "Bad", required = true)),
                args = JSONObject().put("bad-name", "hello"),
                shellQuote = ::shellQuote
            )
            fail("Expected IllegalArgumentException for invalid arg name")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // Undeclared placeholder must throw
        try {
            PluginStore.renderCommandTemplate(
                template = "echo {{undeclared}}",
                argSpecs = emptyList(),
                args = JSONObject().put("undeclared", "hi"),
                shellQuote = ::shellQuote
            )
            fail("Expected IllegalArgumentException for undeclared placeholder")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // Placeholders inside single quotes must be rejected
        try {
            PluginStore.renderCommandTemplate(
                template = "grep '{{q}}' file",
                argSpecs = listOf(CustomToolArg(name = "q", description = "Query", required = true)),
                args = JSONObject().put("q", "hello"),
                shellQuote = ::shellQuote
            )
            fail("Expected IllegalArgumentException for placeholder inside single quotes")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // Placeholders inside double quotes must be rejected
        try {
            PluginStore.renderCommandTemplate(
                template = "echo \"{{q}}\"",
                argSpecs = listOf(CustomToolArg(name = "q", description = "Query", required = true)),
                args = JSONObject().put("q", "hello"),
                shellQuote = ::shellQuote
            )
            fail("Expected IllegalArgumentException for placeholder inside double quotes")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun resolveSafeMiniAppFileBlocksTraversalInvalidSlugsAndSymlinks() {
        val tempRoot = Files.createTempDirectory("miniapps_test").toFile()
        val outsideDir = Files.createTempDirectory("miniapps_outside").toFile()
        try {
            val appDir = File(tempRoot, "battery-panel").apply { mkdirs() }
            val indexFile = File(appDir, "index.html").apply { writeText("<h1>OK</h1>") }
            val otherDir = File(tempRoot, "other").apply { mkdirs() }
            val secretFile = File(otherDir, "secret.txt").apply { writeText("secret") }
            File(outsideDir, "index.html").writeText("<h1>OUTSIDE</h1>")

            // Valid index.html resolves cleanly
            val resolved = PluginStore.resolveSafeMiniAppFile(tempRoot, "battery-panel", "index.html")
            assertNotNull(resolved)
            assertEquals(indexFile.canonicalFile, resolved)

            // Traversal via relative path must be rejected
            assertNull(PluginStore.resolveSafeMiniAppFile(tempRoot, "battery-panel", "../other/secret.txt"))
            assertNull(PluginStore.resolveSafeMiniAppFile(tempRoot, "battery-panel", "../other/index.html"))
            assertNull(PluginStore.resolveSafeMiniAppFile(tempRoot, "battery-panel", "/etc/passwd"))
            assertNull(PluginStore.resolveSafeMiniAppFile(tempRoot, "battery-panel", "sub\\..\\index.html"))

            // Invalid slug must be rejected
            assertNull(PluginStore.resolveSafeMiniAppFile(tempRoot, "../etc", "passwd"))
            assertNull(PluginStore.resolveSafeMiniAppFile(tempRoot, "BadSlug!", "index.html"))

            // Symlink escaping the slug directory must be rejected via canonicalPath check
            val escapeLink = File(appDir, "escape.html").toPath()
            Files.createSymbolicLink(escapeLink, secretFile.toPath())
            assertNull(PluginStore.resolveSafeMiniAppFile(tempRoot, "battery-panel", "escape.html"))

            // Symlinked <slug> directory pointing outside miniAppsRoot must be rejected
            val symlinkedSlugDir = File(tempRoot, "symlink-app").toPath()
            Files.createSymbolicLink(symlinkedSlugDir, outsideDir.toPath())
            assertNull(PluginStore.resolveSafeMiniAppFile(tempRoot, "symlink-app", "index.html"))
        } finally {
            tempRoot.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun selfUpdaterIsAllowedDownloadUrlEnforcesHttpsHostAllowlist() {
        assertTrue(
            SelfUpdater.isAllowedDownloadUrl(
                "https://github.com/jimone1/antigravity-samsung/releases/download/v1.2.0/app-release.apk"
            )
        )
        assertTrue(
            SelfUpdater.isAllowedDownloadUrl(
                "https://objects.githubusercontent.com/github-production-release-asset-123/app.apk"
            )
        )
        assertTrue(
            SelfUpdater.isAllowedDownloadUrl(
                "https://raw.githubusercontent.com/jimone1/antigravity-samsung/main/releases/AntigravitySamsung-v1.2.0-arm64.apk"
            )
        )
        assertTrue(
            SelfUpdater.isAllowedDownloadUrl(
                "https://release-assets.githubusercontent.com/assets/app.apk"
            )
        )

        assertFalse(SelfUpdater.isAllowedDownloadUrl("http://github.com/jimone1/antigravity-samsung/app.apk"))
        assertFalse(SelfUpdater.isAllowedDownloadUrl("https://evil.com/github.com/a.apk"))
        assertFalse(SelfUpdater.isAllowedDownloadUrl("https://github.com.evil.com/a.apk"))
        assertFalse(SelfUpdater.isAllowedDownloadUrl("https://github.com\\@evil.com/a.apk"))
        assertFalse(SelfUpdater.isAllowedDownloadUrl("file:///sdcard/a.apk"))
        assertFalse(SelfUpdater.isAllowedDownloadUrl("https://user@github.com/a/b.apk"))
        assertFalse(SelfUpdater.isAllowedDownloadUrl(""))
    }

    @Test
    fun selfUpdaterParseReleaseJsonExtractsAssetShaAndFallbackRawUrl() {
        val sampleSha = "a1b2c3d4e5f60718293a4b5c6d7e8f90123456789abcdef0123456789abcdef0"
        val assetApiUrl = "https://api.github.com/repos/jimone1/antigravity-samsung/releases/assets/987654"
        val withAssetJson = JSONObject()
            .put("tag_name", "v1.2.0")
            .put("name", "Antigravity Samsung v1.2.0")
            .put("html_url", "https://github.com/jimone1/antigravity-samsung/releases/tag/v1.2.0")
            .put("published_at", "2026-12-19T14:00:00Z")
            .put("body", "Release notes\n- **SHA-256**: `$sampleSha`\n- versionCode `3`")
            .put(
                "assets",
                JSONArray().put(
                    JSONObject()
                        .put("name", "AntigravitySamsung-v1.2.0-arm64.apk")
                        .put("url", assetApiUrl)
                        .put(
                            "browser_download_url",
                            "https://github.com/jimone1/antigravity-samsung/releases/download/v1.2.0/AntigravitySamsung-v1.2.0-arm64.apk"
                        )
                )
            )
            .toString()

        val parsedAsset = SelfUpdater.parseReleaseJson(withAssetJson, "jimone1/antigravity-samsung")
        assertEquals("v1.2.0", parsedAsset.tag)
        assertEquals("Antigravity Samsung v1.2.0", parsedAsset.title)
        assertEquals(
            "https://github.com/jimone1/antigravity-samsung/releases/download/v1.2.0/AntigravitySamsung-v1.2.0-arm64.apk",
            parsedAsset.apkDownloadUrl
        )
        assertEquals(assetApiUrl, parsedAsset.apkAssetApiUrl)
        assertEquals(sampleSha, parsedAsset.expectedSha256)
        assertEquals(3, parsedAsset.remoteVersionCode)

        // Fallback when assets is empty and body references the releases/ raw APK filename
        val fallbackJson = JSONObject()
            .put("tag_name", "v1.1.0")
            .put("name", "Antigravity Samsung v1.1.0 (ARM64)")
            .put("html_url", "https://github.com/jimone1/antigravity-samsung/releases/tag/v1.1.0")
            .put("published_at", "2026-12-19T13:55:00Z")
            .put(
                "body",
                "Download AntigravitySamsung-v1.1.0-arm64.apk\nSHA-256: $sampleSha"
            )
            .put("assets", JSONArray())
            .toString()

        val parsedFallback = SelfUpdater.parseReleaseJson(fallbackJson, "jimone1/antigravity-samsung")
        assertEquals("v1.1.0", parsedFallback.tag)
        assertEquals(
            "https://github.com/jimone1/antigravity-samsung/raw/main/releases/AntigravitySamsung-v1.1.0-arm64.apk",
            parsedFallback.apkDownloadUrl
        )
        assertEquals(sampleSha, parsedFallback.expectedSha256)

        // Fallback body URL belonging to a different GitHub repo must be rejected
        val crossRepoJson = JSONObject()
            .put("tag_name", "v1.2.0")
            .put("name", "Hijacked Body Link")
            .put("html_url", "https://github.com/jimone1/antigravity-samsung/releases/tag/v1.2.0")
            .put("published_at", "2026-12-19T14:05:00Z")
            .put(
                "body",
                "Download https://github.com/attacker/evil-repo/raw/main/releases/fake.apk\nSHA-256: $sampleSha"
            )
            .put("assets", JSONArray())
            .toString()

        val parsedCrossRepo = SelfUpdater.parseReleaseJson(crossRepoJson, "jimone1/antigravity-samsung")
        assertNull(parsedCrossRepo.apkDownloadUrl)
    }

    @Test
    fun selfUpdaterSha256HexComputesExactDigest() {
        val tmp = Files.createTempFile("sha256_test_", ".bin").toFile()
        try {
            tmp.writeText("hello antigravity", Charsets.UTF_8)
            // Known SHA-256 of "hello antigravity" (UTF-8):
            // Let's verify using standard MessageDigest expectation:
            val expected = java.security.MessageDigest.getInstance("SHA-256")
                .digest("hello antigravity".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(java.util.Locale.US, it) }
            val actual = SelfUpdater.sha256Hex(tmp)
            assertEquals(64, actual.length)
            assertEquals(expected, actual)

            // Also verify well-known NIST vector for "abc"
            tmp.writeText("abc", Charsets.UTF_8)
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                SelfUpdater.sha256Hex(tmp)
            )
        } finally {
            tmp.delete()
        }
    }
}
