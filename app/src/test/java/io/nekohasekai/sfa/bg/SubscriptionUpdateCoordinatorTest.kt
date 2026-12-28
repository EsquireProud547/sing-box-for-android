package io.nekohasekai.sfa.bg

import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.database.TypedProfile
import io.nekohasekai.sfa.utils.HTTPClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class SubscriptionUpdateCoordinatorTest {
    private fun sampleProfile(
        id: Long = 1L,
        url: String = "https://sub.example.com/a",
        ua: String = "",
        useProxy: Boolean = false,
        autoUpdate: Boolean = true,
    ): Profile = Profile(
        id = id,
        name = "Test",
        typed = TypedProfile().apply {
            type = TypedProfile.Type.Remote
            remoteURL = url
            customUserAgent = ua
            updateViaProxy = useProxy
            this.autoUpdate = autoUpdate
        },
    )

    @Test
    fun `canCommit detects deleted and stale profiles`() {
        val original = sampleProfile()
        val expected = original.fetchIdentity()

        assertEquals(
            SubscriptionCommitStatus.DELETED_SKIPPED,
            SubscriptionUpdateCoordinator.canCommit(null, expected, requireAutoUpdate = false),
        )
        assertEquals(
            SubscriptionCommitStatus.STALE_SKIPPED,
            SubscriptionUpdateCoordinator.canCommit(
                sampleProfile(url = "https://sub.example.com/changed"),
                expected,
                requireAutoUpdate = false,
            ),
        )
        assertEquals(
            SubscriptionCommitStatus.STALE_SKIPPED,
            SubscriptionUpdateCoordinator.canCommit(
                sampleProfile(autoUpdate = false),
                expected,
                requireAutoUpdate = true,
            ),
        )
        assertEquals(
            SubscriptionCommitStatus.UPDATED,
            SubscriptionUpdateCoordinator.canCommit(
                sampleProfile(autoUpdate = true),
                expected,
                requireAutoUpdate = true,
            ),
        )
    }

    @Test
    fun `withProfilesLock acquires in sorted order without deadlock`() = runTest {
        val log = mutableListOf<String>()
        val jobs = listOf(
            async {
                SubscriptionUpdateCoordinator.withProfilesLock(listOf(3L, 1L, 2L)) {
                    delay(20L)
                    synchronized(log) { log.add("a") }
                }
            },
            async {
                SubscriptionUpdateCoordinator.withProfilesLock(listOf(2L, 3L, 1L)) {
                    delay(20L)
                    synchronized(log) { log.add("b") }
                }
            },
        )
        jobs.awaitAll()
        assertEquals(2, log.size)
    }

    @Test
    fun `metered subscription userinfo normalized when expire matches response date`() {
        val serverEpoch = 1_700_000_000L
        val metered = HTTPClient.parseSubscriptionUserInfo(
            header = "upload=100; download=200; total=1073741824; expire=${serverEpoch + 10}",
            responseDateEpochSeconds = serverEpoch,
        )
        assertNotNull(metered)
        assertEquals(0L, metered!!.total)
        assertEquals(0L, metered.expire)

        val normal = HTTPClient.parseSubscriptionUserInfo(
            header = "upload=100; download=200; total=1073741824; expire=${serverEpoch + 86400}",
            responseDateEpochSeconds = serverEpoch,
        )
        assertNotNull(normal)
        assertEquals(1073741824L, normal!!.total)
        assertEquals(serverEpoch + 86400, normal.expire)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `validateNonHtmlPayload rejects HTML error page`() {
        HTTPClient.validateNonHtmlPayload("<!DOCTYPE html><html><body>502 Bad Gateway</body></html>")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `validateNonHtmlPayload rejects BOM-prefixed HTML error page`() {
        HTTPClient.validateNonHtmlPayload("\uFEFF  <!doctype html><html><body>Captive Portal</body></html>")
    }

    @Test
    fun `isAutoUpdateStillDue skips recently updated profiles`() {
        val now = 1_700_000_000_000L
        val recent = sampleProfile().apply {
            typed.autoUpdateInterval = 60
            typed.lastUpdated = Date(now - 5 * 60_000L)
        }
        val overdue = sampleProfile().apply {
            typed.autoUpdateInterval = 60
            typed.lastUpdated = Date(now - 61 * 60_000L)
        }
        assertFalse(SubscriptionUpdateCoordinator.isAutoUpdateStillDue(recent, nowMs = now))
        assertTrue(SubscriptionUpdateCoordinator.isAutoUpdateStillDue(overdue, nowMs = now))
    }

    @Test
    fun `validateNonHtmlPayload accepts JSON config`() {
        HTTPClient.validateNonHtmlPayload("""{"outbounds": [{"type": "direct", "tag": "direct"}]}""")
    }

    @Test
    fun `withProfilesLock propagates CancellationException and releases locks`() = runTest {
        var caught = false
        try {
            SubscriptionUpdateCoordinator.withProfilesLock(listOf(42L, 7L)) {
                throw CancellationException("cancelled")
            }
        } catch (_: CancellationException) {
            caught = true
        }
        assertTrue(caught)
        // Verify locks were released so a follow-up acquisition succeeds immediately.
        var reacquired = false
        SubscriptionUpdateCoordinator.withProfilesLock(listOf(7L, 42L)) {
            reacquired = true
        }
        assertTrue(reacquired)
    }
}
