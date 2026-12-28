package io.nekohasekai.sfa.override

import io.nekohasekai.sfa.compose.screen.override.detectOverrideType
import io.nekohasekai.sfa.compose.screen.override.extractOverrideNameFromFileName
import io.nekohasekai.sfa.compose.screen.override.extractOverrideNameFromUrl
import io.nekohasekai.sfa.compose.screen.override.validateRemoteOverrideBody
import io.nekohasekai.sfa.database.OverrideItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OverrideImportHelperTest {
    @Test
    fun `detectOverrideType prefers extension including query and fragment`() {
        assertEquals(
            OverrideItem.TYPE_YAML,
            detectOverrideType("https://example.com/patch.yaml?raw=1#section", "const a = 1;"),
        )
        assertEquals(
            OverrideItem.TYPE_YAML,
            detectOverrideType("rules.YML", "{}"),
        )
        assertEquals(
            OverrideItem.TYPE_JS,
            detectOverrideType("https://example.com/script.js?token=abc", "{\"a\":1}"),
        )
        assertEquals(
            OverrideItem.TYPE_JSON,
            detectOverrideType("override.json", "function main(c) { return c; }"),
        )
    }

    @Test
    fun `detectOverrideType sniffs content when no extension`() {
        assertEquals(
            OverrideItem.TYPE_JSON,
            detectOverrideType(null, "  { \"log\": { \"level\": \"info\" } }  "),
        )
        assertEquals(
            OverrideItem.TYPE_JSON,
            detectOverrideType(
                "custom.txt",
                """
                // Leading comment on JSONC override
                {
                  "dns": { "strategy": "prefer_ipv4" },
                }
                """.trimIndent(),
            ),
        )
        assertEquals(
            OverrideItem.TYPE_JSON,
            detectOverrideType(
                null,
                "/* block comment */\n{ \"route\": { \"final\": \"direct\" } }\n// trailing comment",
            ),
        )
        assertEquals(
            OverrideItem.TYPE_JS,
            detectOverrideType("https://example.com/override", "function main(config) { return config; }"),
        )
        assertEquals(
            OverrideItem.TYPE_JS,
            detectOverrideType(null, "const x = (c) => c;"),
        )
        assertEquals(
            OverrideItem.TYPE_YAML,
            detectOverrideType(
                "custom.txt",
                """
                # comment
                +rules:
                  - ip_is_private: true
                """.trimIndent(),
            ),
        )
        assertEquals(
            OverrideItem.TYPE_JS,
            detectOverrideType(null, "   "),
        )
    }

    @Test
    fun `detectOverrideType does not throw on JS or YAML containing unterminated block-comment token`() {
        assertEquals(
            OverrideItem.TYPE_JS,
            detectOverrideType(
                "https://example.com/override",
                "function main(config) { const glob = 'https://example.com/*'; return config; }",
            ),
        )
        assertEquals(
            OverrideItem.TYPE_JS,
            detectOverrideType(null, "const re = /https?:\\/\\/*/;"),
        )
        assertEquals(
            OverrideItem.TYPE_YAML,
            detectOverrideType(
                null,
                """
                path: /api/*
                outbound: direct
                """.trimIndent(),
            ),
        )
        assertEquals(
            OverrideItem.TYPE_JS,
            detectOverrideType(null, "/* unterminated comment\nfunction main(c) { return c; }"),
        )
    }

    @Test
    fun `extractOverrideNameFromFileName strips known extensions`() {
        assertEquals("my-patch", extractOverrideNameFromFileName("my-patch.yaml"))
        assertEquals("script", extractOverrideNameFromFileName("/storage/emulated/0/Download/script.js"))
        assertEquals("config", extractOverrideNameFromFileName("config.JSON"))
        assertEquals("notes", extractOverrideNameFromFileName("notes.txt"))
        assertEquals("custom.v1", extractOverrideNameFromFileName("custom.v1"))
        assertEquals("", extractOverrideNameFromFileName(null))
    }

    @Test
    fun `extractOverrideNameFromUrl handles query, encoded, and root urls`() {
        assertEquals(
            "my-override",
            extractOverrideNameFromUrl("https://example.com/scripts/my-override.js?raw=1#top"),
        )
        assertEquals(
            "分流规则",
            extractOverrideNameFromUrl("https://example.com/rules/%E5%88%86%E6%B5%81%E8%A7%84%E5%88%99.yaml?dl=1"),
        )
        assertEquals(
            "example.com",
            extractOverrideNameFromUrl("https://example.com/"),
        )
        assertEquals(
            "",
            extractOverrideNameFromUrl("not a valid url ://"),
        )
    }

    @Test
    fun `validateRemoteOverrideBody rejects empty, HTML, and malformed YAML while accepting valid overrides`() {
        validateRemoteOverrideBody("function main(c) { return c; }", OverrideItem.TYPE_JS)
        validateRemoteOverrideBody("log:\n  level: info\n", OverrideItem.TYPE_YAML)
        validateRemoteOverrideBody("""{"log": {"level": "info"}}""", OverrideItem.TYPE_JSON)

        assertThrows(IllegalArgumentException::class.java) {
            validateRemoteOverrideBody("   ", OverrideItem.TYPE_JS)
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateRemoteOverrideBody("\uFEFF<!DOCTYPE html><html><body>404</body></html>", OverrideItem.TYPE_JS)
        }
        assertThrows(Exception::class.java) {
            validateRemoteOverrideBody("- not-an-object", OverrideItem.TYPE_YAML)
        }
    }
}
