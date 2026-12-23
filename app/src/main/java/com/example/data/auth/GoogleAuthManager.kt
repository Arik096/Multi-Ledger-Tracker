package com.example.data.auth

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialInterruptedException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

tailrec fun Context?.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

sealed interface AuthResult {
    data class Success(val user: FirebaseUser) : AuthResult
    data object Cancelled : AuthResult
    data class Error(val message: String, val isNoAccount: Boolean = false) : AuthResult
}

class GoogleAuthManager(
    private val context: Context,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance()
) {
    private val credentialManager = CredentialManager.create(context.applicationContext)
    private val isSignInInProgress = AtomicBoolean(false)

    val currentUser: FirebaseUser?
        get() = auth.currentUser

    fun authStateFlow(): Flow<FirebaseUser?> = callbackFlow {
        val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
            trySend(firebaseAuth.currentUser)
        }
        auth.addAuthStateListener(listener)
        trySend(auth.currentUser)
        awaitClose { auth.removeAuthStateListener(listener) }
    }

    private fun resolveWebClientId(targetContext: Context): String? {
        return runCatching {
            targetContext.getString(R.string.default_web_client_id).takeIf { it.isNotBlank() }
        }.getOrNull() ?: runCatching {
            context.applicationContext.getString(R.string.default_web_client_id).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    suspend fun signInWithGoogle(activityContext: Context? = null): AuthResult {
        val targetActivity = activityContext.findActivity()
            ?: context.findActivity()
            ?: return AuthResult.Error("Unable to launch Google Sign-In without an active screen.")

        val serverClientId = resolveWebClientId(targetActivity)
            ?: return AuthResult.Error("Google Sign-In configuration missing: default_web_client_id not found.")

        if (!isSignInInProgress.compareAndSet(false, true)) {
            Log.w(TAG, "Ignoring duplicate sign-in request while another is already active")
            return AuthResult.Cancelled
        }

        return try {
            val activeManager = CredentialManager.create(targetActivity)

            // Use strictly one option (GetSignInWithGoogleOption) per interactive request.
            // Never fall back to GetGoogleIdOption (One Tap), which has cooldowns and masks
            // real configuration/Play Services errors as NoCredentialException.
            val signInWithGoogleOption = GetSignInWithGoogleOption.Builder(serverClientId)
                .build()
            val request = GetCredentialRequest.Builder()
                .addCredentialOption(signInWithGoogleOption)
                .build()

            val result = activeManager.getCredential(
                request = request,
                context = targetActivity
            )

            val credential = result.credential
            if (credential is CustomCredential &&
                credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
                val idToken = googleIdTokenCredential.idToken
                if (idToken.isBlank()) {
                    return AuthResult.Error("Google ID token is empty. Please try again.")
                }
                val authCredential = GoogleAuthProvider.getCredential(idToken, null)
                val authResult = auth.signInWithCredential(authCredential).await()
                val user = authResult.user
                if (user != null) {
                    AuthResult.Success(user)
                } else {
                    AuthResult.Error("Failed to obtain signed-in Google user.")
                }
            } else {
                AuthResult.Error("Unsupported credential type: ${credential.type}")
            }
        } catch (e: GetCredentialCancellationException) {
            Log.w(TAG, "Google Sign-In cancelled or dismissed: ${e.message}", e)
            AuthResult.Cancelled
        } catch (e: NoCredentialException) {
            Log.e(TAG, "NoCredentialException during Google Sign-In: ${e.message}", e)
            AuthResult.Error(
                message = "No Google account found on this device. Please add a Google account in your phone Settings and try again.",
                isNoAccount = true
            )
        } catch (e: GetCredentialInterruptedException) {
            Log.w(TAG, "Google Sign-In interrupted: ${e.message}", e)
            AuthResult.Error("Sign-in was interrupted. Please try again.")
        } catch (e: GetCredentialProviderConfigurationException) {
            Log.e(TAG, "Credential provider misconfigured: ${e.message}", e)
            AuthResult.Error("Google Play Services is unavailable or outdated. Please update Google Play Services and try again.")
        } catch (e: GetCredentialUnsupportedException) {
            Log.e(TAG, "Credential manager unsupported: ${e.message}", e)
            AuthResult.Error("Google Sign-In is not supported on this device configuration.")
        } catch (e: GetCredentialException) {
            Log.e(TAG, "GetCredentialException during sign-in: type=${e.type}, msg=${e.message}", e)
            AuthResult.Error(e.localizedMessage ?: "Google Sign-In failed (${e.type}).")
        } catch (e: GoogleIdTokenParsingException) {
            Log.e(TAG, "Failed to parse Google ID token", e)
            AuthResult.Error("Received an invalid Google Sign-In response. Please try again.")
        } catch (e: FirebaseAuthException) {
            Log.e(TAG, "FirebaseAuthException during sign-in: code=${e.errorCode}, msg=${e.message}", e)
            AuthResult.Error(e.localizedMessage ?: "Authentication failed (${e.errorCode}).")
        } catch (e: CancellationException) {
            // Re-throw coroutine cancellation so composition unmount never logs as failure
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error during Google Sign-In", e)
            AuthResult.Error(e.localizedMessage ?: "Authentication failed. Please try again.")
        } finally {
            isSignInInProgress.set(false)
        }
    }

    suspend fun trySilentSignIn(activityContext: Context? = null): AuthResult {
        if (auth.currentUser != null) {
            return AuthResult.Success(auth.currentUser!!)
        }
        if (isSignInInProgress.get()) {
            return AuthResult.Cancelled
        }
        val targetActivity = activityContext.findActivity() ?: return AuthResult.Cancelled
        val serverClientId = resolveWebClientId(targetActivity) ?: return AuthResult.Cancelled
        return try {
            val googleIdOption = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(true)
                .setServerClientId(serverClientId)
                .setAutoSelectEnabled(true)
                .build()

            val request = GetCredentialRequest.Builder()
                .addCredentialOption(googleIdOption)
                .build()

            val activeManager = CredentialManager.create(targetActivity)
            val result = activeManager.getCredential(
                request = request,
                context = targetActivity
            )

            val credential = result.credential
            if (credential is CustomCredential &&
                credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                val googleIdTokenCredential = GoogleIdTokenCredential.createFrom(credential.data)
                val authCredential = GoogleAuthProvider.getCredential(googleIdTokenCredential.idToken, null)
                val authResult = auth.signInWithCredential(authCredential).await()
                val user = authResult.user
                if (user != null) {
                    AuthResult.Success(user)
                } else {
                    AuthResult.Cancelled
                }
            } else {
                AuthResult.Cancelled
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Silent sign-in unavailable: ${e.message}")
            AuthResult.Cancelled
        }
    }

    suspend fun signOut() {
        withContext(NonCancellable) {
            try {
                credentialManager.clearCredentialState(ClearCredentialStateRequest())
            } catch (e: Exception) {
                Log.w(TAG, "Error clearing credentials during sign-out: ${e.message}")
            } finally {
                auth.signOut()
            }
        }
    }

    private companion object {
        const val TAG = "GoogleAuthManager"
    }
}
