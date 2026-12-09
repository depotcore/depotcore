package io.github.depotcore.amphora

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Persisted host authorization entry keyed by `(packageName, certSha256)` — never by recyclable UID. */
data class ApprovedHost(val packageName: String, val certSha256: String, val label: String, val approvedAt: Long) {
    /** Short human-readable fingerprint (first 16 hex chars grouped in 4s) for the approval UI. */
    fun shortFingerprint(): String = HostApprovals.formatShortFingerprint(certSha256)
}

/** Resolved metadata for one package belonging to a calling Binder UID. */
data class CallerPackageInfo(val packageName: String, val label: String, val certSha256: String)

/** Platform abstraction so host identity verification is fully unit-testable on the JVM. */
interface HostIdentityResolver {
    fun isSameSignerAsSelf(callerUid: Int): Boolean
    fun packagesForUid(callerUid: Int): List<String>
    fun hasSigningCertificate(packageName: String, certSha256Hex: String): Boolean
    fun describePackages(callerUid: Int): List<CallerPackageInfo>
}

/** Persistence abstraction for approved host entries. */
interface HostApprovalStore {
    fun loadAll(): List<ApprovedHost>
    fun saveAll(entries: List<ApprovedHost>)
}

/**
 * Caller-authorization gate for exported [SteamPluginService] Binder endpoints (DC-1).
 *
 * Protects Steam credentials (`refreshToken` in `auth.bin`), owned-library queries, F2P license
 * claims, and CM session handoff against arbitrary third-party apps binding to the exported
 * plugin service:
 * - Same-signer callers (`checkSignatures == SIGNATURE_MATCH`) are auto-trusted for zero-friction
 *   local development and official co-signed builds.
 * - All other callers must have EVERY package in `getPackagesForUid(callerUid)` explicitly
 *   approved by the user in [SteamSetupActivity], verified via `hasSigningCertificate(..., SHA256)`
 *   (compatible with APK Signature Scheme v3 key rotation).
 * - Approvals are keyed by `(packageName, certSha256)` rather than UID, because Android recycles
 *   UIDs across uninstalls and already isolates plugin data per Android user/work profile.
 */
class HostApprovals(
    private val resolver: HostIdentityResolver,
    private val store: HostApprovalStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
) {
    private data class CachedVerdict(val approved: Boolean, val checkedAt: Long)

    private val lock = Any()
    private val uidCache = ConcurrentHashMap<Int, CachedVerdict>()

    fun isSameSigner(callerUid: Int): Boolean = callerUid > 0 && resolver.isSameSignerAsSelf(callerUid)

    fun isApproved(callerUid: Int): Boolean {
        if (callerUid <= 0) return false
        if (resolver.isSameSignerAsSelf(callerUid)) return true
        val now = clock()
        uidCache[callerUid]?.let { cached ->
            if (now - cached.checkedAt in 0 until cacheTtlMs) return cached.approved
        }
        val approved = evaluateUid(callerUid)
        uidCache[callerUid] = CachedVerdict(approved, now)
        return approved
    }

    fun describeCaller(callerUid: Int): List<CallerPackageInfo> {
        if (callerUid <= 0) return emptyList()
        return resolver.describePackages(callerUid)
    }

    fun approveUid(callerUid: Int): List<ApprovedHost> {
        if (callerUid <= 0) return emptyList()
        val described = resolver.describePackages(callerUid)
        if (described.isEmpty()) return emptyList()
        val now = clock()
        synchronized(lock) {
            val existing = store.loadAll().associateByTo(LinkedHashMap()) { it.packageName }
            val added = ArrayList<ApprovedHost>(described.size)
            for (pkg in described) {
                val entry = ApprovedHost(
                    packageName = pkg.packageName,
                    certSha256 = pkg.certSha256.lowercase(Locale.ROOT),
                    label = pkg.label.ifBlank { pkg.packageName },
                    approvedAt = now,
                )
                existing[pkg.packageName] = entry
                added += entry
            }
            store.saveAll(existing.values.toList())
            uidCache.clear()
            return added
        }
    }

    fun revokePackage(packageName: String) {
        synchronized(lock) {
            val remaining = store.loadAll().filterNot { it.packageName == packageName }
            store.saveAll(remaining)
            uidCache.clear()
        }
    }

    fun listApproved(): List<ApprovedHost> = synchronized(lock) {
        store.loadAll().sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    fun invalidateCache() {
        uidCache.clear()
    }

    private fun evaluateUid(callerUid: Int): Boolean {
        val pkgs = resolver.packagesForUid(callerUid)
        if (pkgs.isEmpty()) return false
        val byPackage = synchronized(lock) { store.loadAll().associateBy { it.packageName } }
        for (pkg in pkgs) {
            val approved = byPackage[pkg] ?: return false
            if (!resolver.hasSigningCertificate(pkg, approved.certSha256)) return false
        }
        return true
    }

    companion object {
        const val DEFAULT_CACHE_TTL_MS: Long = 30_000L
        private const val PREFS_NAME = "steam_host_approvals_v1"
        private const val KEY_ENTRIES = "approved_hosts"

        fun create(context: Context): HostApprovals {
            val appCtx = context.applicationContext
            return HostApprovals(
                resolver = AndroidHostIdentityResolver(appCtx),
                store = PrefsHostApprovalStore(appCtx),
            )
        }

        fun formatShortFingerprint(sha256Hex: String): String {
            val clean = sha256Hex.trim().uppercase(Locale.ROOT).take(16)
            return clean.chunked(4).joinToString(":")
        }

        internal fun hexToBytes(hex: String): ByteArray? {
            if (hex.length != 64) return null
            val out = ByteArray(32)
            for (i in 0 until 32) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b.toInt() and 0xff))
            }
            return sb.toString()
        }
    }
}

private class AndroidHostIdentityResolver(private val context: Context) : HostIdentityResolver {
    private val pm: PackageManager = context.packageManager

    override fun isSameSignerAsSelf(callerUid: Int): Boolean =
        runCatching { pm.checkSignatures(Process.myUid(), callerUid) == PackageManager.SIGNATURE_MATCH }
            .getOrDefault(false)

    override fun packagesForUid(callerUid: Int): List<String> =
        runCatching { pm.getPackagesForUid(callerUid)?.toList().orEmpty() }.getOrDefault(emptyList())

    override fun hasSigningCertificate(packageName: String, certSha256Hex: String): Boolean {
        val certBytes = HostApprovals.hexToBytes(certSha256Hex) ?: return false
        return runCatching {
            pm.hasSigningCertificate(packageName, certBytes, PackageManager.CERT_INPUT_SHA256)
        }.getOrDefault(false)
    }

    override fun describePackages(callerUid: Int): List<CallerPackageInfo> {
        val pkgs = packagesForUid(callerUid)
        val out = ArrayList<CallerPackageInfo>(pkgs.size)
        for (pkg in pkgs) {
            val cert = primaryCertSha256(pkg) ?: continue
            val label = runCatching {
                val appInfo = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(appInfo)?.toString()?.takeIf { it.isNotBlank() }
            }.getOrNull() ?: pkg
            out += CallerPackageInfo(packageName = pkg, label = label, certSha256 = cert)
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun primaryCertSha256(packageName: String): String? = runCatching {
        val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signers = info.signingInfo?.let { si ->
            if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        }
        val primary = signers?.lastOrNull() ?: signers?.firstOrNull() ?: return@runCatching null
        HostApprovals.sha256Hex(primary.toByteArray())
    }.getOrNull()
}

private class PrefsHostApprovalStore(context: Context) : HostApprovalStore {
    private val prefs = context.getSharedPreferences("steam_host_approvals_v1", Context.MODE_PRIVATE)

    override fun loadAll(): List<ApprovedHost> {
        val raw = prefs.getString("approved_hosts", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<ApprovedHost>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pkg = obj.optString("packageName").trim()
                val cert = obj.optString("certSha256").trim().lowercase(Locale.ROOT)
                if (pkg.isEmpty() || cert.length != 64) continue
                list += ApprovedHost(
                    packageName = pkg,
                    certSha256 = cert,
                    label = obj.optString("label").ifBlank { pkg },
                    approvedAt = obj.optLong("approvedAt", 0L),
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    override fun saveAll(entries: List<ApprovedHost>) {
        val arr = JSONArray()
        for (entry in entries) {
            arr.put(
                JSONObject()
                    .put("packageName", entry.packageName)
                    .put("certSha256", entry.certSha256.lowercase(Locale.ROOT))
                    .put("label", entry.label)
                    .put("approvedAt", entry.approvedAt),
            )
        }
        prefs.edit().putString("approved_hosts", arr.toString()).apply()
    }
}
