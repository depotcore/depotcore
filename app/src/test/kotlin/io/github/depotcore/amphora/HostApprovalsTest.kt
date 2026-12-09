package io.github.depotcore.amphora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostApprovalsTest {
    private class InMemoryApprovalStore : HostApprovalStore {
        private var entries: List<ApprovedHost> = emptyList()
        override fun loadAll(): List<ApprovedHost> = entries
        override fun saveAll(entries: List<ApprovedHost>) {
            this.entries = entries.toList()
        }
    }

    private class FakeResolver : HostIdentityResolver {
        val sameSignerUids = HashSet<Int>()
        val packagesByUid = HashMap<Int, List<String>>()
        val certsByPackage = HashMap<String, String>()
        val labelsByPackage = HashMap<String, String>()

        override fun isSameSignerAsSelf(callerUid: Int): Boolean = callerUid in sameSignerUids
        override fun packagesForUid(callerUid: Int): List<String> = packagesByUid[callerUid].orEmpty()
        override fun hasSigningCertificate(packageName: String, certSha256Hex: String): Boolean =
            certsByPackage[packageName]?.equals(certSha256Hex, ignoreCase = true) == true

        override fun describePackages(callerUid: Int): List<CallerPackageInfo> =
            packagesForUid(callerUid).mapNotNull { pkg ->
                val cert = certsByPackage[pkg] ?: return@mapNotNull null
                CallerPackageInfo(pkg, labelsByPackage[pkg] ?: pkg, cert)
            }
    }

    private val certA = "a".repeat(64)
    private val certB = "b".repeat(64)
    private val certAttacker = "f".repeat(64)

    @Test
    fun unapprovedHostIsRejectedUntilExplicitlyApprovedAndCertificateMatches() {
        var now = 1_000L
        val resolver = FakeResolver().apply {
            packagesByUid[10100] = listOf("build.amphora")
            certsByPackage["build.amphora"] = certA
            labelsByPackage["build.amphora"] = "Amphora"
        }
        val approvals = HostApprovals(resolver, InMemoryApprovalStore(), clock = { now })

        assertFalse("unknown host must be rejected", approvals.isApproved(10100))

        val added = approvals.approveUid(10100)
        assertEquals(1, added.size)
        assertTrue("approved host must pass", approvals.isApproved(10100))

        // Certificate change (re-signed APK) must invalidate approval once cache expires or is cleared.
        resolver.certsByPackage["build.amphora"] = certAttacker
        approvals.invalidateCache()
        assertFalse("re-signed host must be rejected", approvals.isApproved(10100))

        // Restore cert and verify revocation works immediately.
        resolver.certsByPackage["build.amphora"] = certA
        approvals.invalidateCache()
        assertTrue(approvals.isApproved(10100))
        approvals.revokePackage("build.amphora")
        assertFalse("revoked host must be rejected", approvals.isApproved(10100))

        // Cache TTL expiration check.
        approvals.approveUid(10100)
        assertTrue(approvals.isApproved(10100))
        resolver.certsByPackage["build.amphora"] = certAttacker
        now += HostApprovals.DEFAULT_CACHE_TTL_MS + 1L
        assertFalse("expired cache must re-verify cert", approvals.isApproved(10100))
    }

    @Test
    fun sameSignerHostIsAutoTrusted() {
        val resolver = FakeResolver().apply {
            sameSignerUids += 10200
            packagesByUid[10200] = listOf("build.amphora.dev")
            certsByPackage["build.amphora.dev"] = certA
        }
        val approvals = HostApprovals(resolver, InMemoryApprovalStore())
        assertTrue(approvals.isApproved(10200))
        assertTrue(approvals.listApproved().isEmpty())
    }

    @Test
    fun sharedUidRequiresEveryPackageToBeApproved() {
        val resolver = FakeResolver().apply {
            packagesByUid[10300] = listOf("com.good.host", "com.unapproved.sibling")
            certsByPackage["com.good.host"] = certA
            certsByPackage["com.unapproved.sibling"] = certB
        }
        val store = InMemoryApprovalStore().apply {
            saveAll(listOf(ApprovedHost("com.good.host", certA, "Good", 1L)))
        }
        val approvals = HostApprovals(resolver, store)
        assertFalse("shared UID with unapproved sibling must be rejected", approvals.isApproved(10300))

        approvals.approveUid(10300)
        assertTrue("shared UID passes once all sibling packages are approved", approvals.isApproved(10300))
    }

    @Test
    fun nonPositiveUidIsAlwaysRejected() {
        val approvals = HostApprovals(FakeResolver(), InMemoryApprovalStore())
        assertFalse(approvals.isApproved(0))
        assertFalse(approvals.isApproved(-1))
    }
}
