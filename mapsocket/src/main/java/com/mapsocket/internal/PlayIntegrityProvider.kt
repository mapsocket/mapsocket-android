package com.mapsocket.internal

import android.content.Context
import com.google.android.play.core.integrity.IntegrityManager
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.IntegrityServiceException
import com.google.android.play.core.integrity.IntegrityTokenRequest
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Play Integrity classic requests (https://developer.android.com/google/play/integrity/classic).
 *
 * The only class that touches the Play Integrity library. It is created only when the app turns `attestation` on and
 * the device runs Android 7.0 (API 24) or later, the library's minSdk; apps that never turn it on never load it.
 *
 * About [cloudProjectNumber], Google's classic-request page says: "Apps exclusively distributed outside of Google Play
 * and SDKs also have to specify their Google Cloud project number through the setCloudProjectNumber() method. Apps on
 * Google Play are linked to a Cloud project in the Play Console and don't need to set the Cloud project number in the
 * request." MapSocket decodes the token with the app's own service account (uploaded in the dashboard), so it is the
 * app's Cloud project that counts, not one of MapSocket's: the number is passed only when the app sets it.
 */
internal class PlayIntegrityProvider(context: Context) : IntegrityProvider {
    private val appContext = context.applicationContext ?: context
    private val manager: IntegrityManager by lazy { IntegrityManagerFactory.create(appContext) }

    override suspend fun requestToken(nonce: String, cloudProjectNumber: Long?): String {
        val builder = IntegrityTokenRequest.builder().setNonce(nonce)
        if (cloudProjectNumber != null) builder.setCloudProjectNumber(cloudProjectNumber)
        val request = builder.build()
        val task = try {
            manager.requestIntegrityToken(request)
        } catch (e: RuntimeException) {
            throw IntegrityProviderException(PlayIntegrityCodes.OTHER, e.message ?: e.javaClass.simpleName, e)
        }
        return suspendCancellableCoroutine { cont ->
            // Completes on whichever thread Play's Task finishes on, not the main thread.
            task.addOnSuccessListener(DIRECT) { response ->
                val token = response.token()
                if (token.isNullOrEmpty()) {
                    cont.resumeWithException(IntegrityProviderException(PlayIntegrityCodes.OTHER, "Empty integrity token"))
                } else {
                    cont.resume(token)
                }
            }
            task.addOnFailureListener(DIRECT) { e -> cont.resumeWithException(map(e)) }
            task.addOnCanceledListener(DIRECT) {
                cont.resumeWithException(IntegrityProviderException(PlayIntegrityCodes.OTHER, "Integrity token request canceled"))
            }
        }
    }

    private fun map(e: Exception): IntegrityProviderException = when (e) {
        is IntegrityServiceException -> IntegrityProviderException(e.errorCode, e.message ?: "Play Integrity error", e)
        else -> IntegrityProviderException(PlayIntegrityCodes.OTHER, e.message ?: e.javaClass.simpleName, e)
    }

    companion object {
        /**
         * Loads `IntegrityManagerFactory` through a direct reference (no reflection): throws NoClassDefFoundError
         * when the app doesn't ship the Play Integrity library. See [AttestationGate.libraryPresent].
         */
        fun probe() {
            IntegrityManagerFactory::class.java.name
        }

        private val DIRECT = Executor { it.run() }
    }
}
