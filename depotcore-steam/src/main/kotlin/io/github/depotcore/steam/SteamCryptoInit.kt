package io.github.depotcore.steam

import android.util.Log
import `in`.dragonbra.javasteam.util.log.LogListener
import `in`.dragonbra.javasteam.util.log.LogManager
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Installs upstream BouncyCastle JCA provider safely on Android.
 *
 * Stock Android registers a stripped provider under the name `"BC"` (missing crypto primitives
 * required by JavaSteam). We remove the stripped `"BC"` entry and *append* upstream
 * [BouncyCastleProvider] rather than inserting at index 1 so `AndroidKeyStore` and Conscrypt
 * remain the default providers for hardware-backed keys and system TLS.
 */
object SteamCryptoInit {
    private const val TAG = "JavaSteam"
    private val initialized = AtomicBoolean(false)

    fun ensureInitialized(enableDebugLogs: Boolean = false) {
        if (!initialized.compareAndSet(false, true)) return
        val existing = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
        if (existing == null || existing.javaClass.name != BouncyCastleProvider::class.java.name) {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
            Security.addProvider(BouncyCastleProvider())
        }
        LogManager.addListener(
            object : LogListener {
                override fun onLog(clazz: Class<*>, message: String?, throwable: Throwable?) {
                    if (!enableDebugLogs && !Log.isLoggable(TAG, Log.DEBUG)) return
                    val name = clazz.simpleName
                    if (throwable != null) {
                        Log.d(TAG, "[$name] $message", throwable)
                    } else {
                        Log.d(TAG, "[$name] $message")
                    }
                }

                override fun onError(clazz: Class<*>, message: String?, throwable: Throwable?) {
                    val name = clazz.simpleName
                    if (throwable != null) {
                        Log.e(TAG, "[$name] $message", throwable)
                    } else {
                        Log.e(TAG, "[$name] $message")
                    }
                }
            },
        )
    }
}
