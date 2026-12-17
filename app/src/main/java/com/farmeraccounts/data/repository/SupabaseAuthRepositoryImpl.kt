package com.farmeraccounts.data.repository

import android.content.Context
import com.farmeraccounts.core.network.EncryptedSessionManager
import com.farmeraccounts.core.network.OwnerAuthPreferences
import com.farmeraccounts.data.sync.SyncRunPreferences
import com.farmeraccounts.domain.repository.AuthFailure
import com.farmeraccounts.domain.repository.AuthFailureCode
import com.farmeraccounts.domain.repository.AuthRepository
import com.farmeraccounts.domain.repository.AuthState
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.exceptions.HttpRequestException
import io.github.jan.supabase.exceptions.RestException
import java.io.IOException
import java.net.HttpRetryException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock

/** Local identity remains available offline; only a matching live session authorizes cloud work. */
class SupabaseAuthRepositoryImpl(context: Context, private val supabaseClient: SupabaseClient?) : AuthRepository {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val preferences = OwnerAuthPreferences(context)
    private val ledgerPreferences = SyncRunPreferences(context)
    private val transition = Mutex()
    @Volatile private var cloudBlocked = true
    private val _authState = MutableStateFlow<AuthState>(AuthState.Unauthenticated)
    override val authState: StateFlow<AuthState> = _authState.asStateFlow()

    init {
        scope.launch {
            transition.withLock {
                if (!preferences.enabled()) return@withLock
                cloudBlocked = false
                val (owner, email) = preferences.identity()
                if (owner != null) _authState.value = AuthState.Offline(owner, email.orEmpty())
                val auth = supabaseClient?.auth ?: return@withLock
                withTimeoutOrNull(10_000) { auth.awaitInitialization() }
                if ((auth.sessionManager as? EncryptedSessionManager)?.storageUnavailable == true) {
                    _authState.value = AuthState.Error(AuthFailure(AuthFailureCode.SECURE_STORAGE).message.orEmpty())
                    return@withLock
                }
                if (!preferences.enabled()) return@withLock
                val session = auth.currentSessionOrNull()
                val user = session?.user
                val binding = ledgerPreferences.boundOwner()
                if (user != null && binding != null && binding != user.id) {
                    preferences.setEnabled(false)
                    clearLocalSession()
                    _authState.value = AuthState.Error(AuthFailure(AuthFailureCode.OWNER_MISMATCH).message.orEmpty())
                } else if (user != null && session.expiresAt > Clock.System.now()) {
                    preferences.rememberIdentity(user.id, user.email.orEmpty())
                    _authState.value = AuthState.Authenticated(user.id, user.email.orEmpty())
                }
            }
        }
    }

    override suspend fun getOwnerId(): String? = withContext(Dispatchers.IO) {
        if (cloudBlocked || !preferences.enabled()) return@withContext null
        val userId = supabaseClient?.auth?.currentUserOrNull()?.id ?: preferences.identity().first
        val bound = ledgerPreferences.boundOwner()
        userId?.takeIf { bound == null || bound == it }
    }

    override suspend fun isCloudAuthorized(ownerId: String): Boolean = withContext(Dispatchers.IO) {
        if (cloudBlocked || !preferences.enabled()) return@withContext false
        val session = supabaseClient?.auth?.currentSessionOrNull() ?: return@withContext false
        val bound = ledgerPreferences.boundOwner()
        session.user?.id == ownerId && session.expiresAt > Clock.System.now() &&
            (bound == null || bound == ownerId) && _authState.value is AuthState.Authenticated
    }

    override suspend fun signIn(email: String, password: String): Result<String> = withContext(Dispatchers.IO) {
        transition.withLock {
            val auth = supabaseClient?.auth
                ?: return@withLock Result.failure(AuthFailure(AuthFailureCode.NOT_CONFIGURED))
            cloudBlocked = true
            _authState.value = AuthState.Unauthenticated
            val generation = preferences.generation()
            try {
                // Discard any candidate/old SDK session before authorizing an explicit login.
                preferences.setEnabled(false)
                withTimeoutOrNull(10_000) { auth.awaitInitialization() }
                clearLocalSession()
                if (!preferences.enableIfCurrent(generation)) throw AuthFailure(AuthFailureCode.SIGNED_OUT)
                auth.signInWith(Email) { this.email = email.trim(); this.password = password }
                val user = auth.currentUserOrNull() ?: throw AuthFailure(AuthFailureCode.SIGN_IN_FAILED)
                val binding = ledgerPreferences.boundOwner()
                if (binding != null && binding != user.id) throw AuthFailure(AuthFailureCode.OWNER_MISMATCH)
                // Recheck after suspensions: a concurrently requested sign-out wins.
                if (!preferences.enabled() || preferences.generation() != generation) throw AuthFailure(AuthFailureCode.SIGNED_OUT)
                preferences.rememberIdentity(user.id, user.email ?: email.trim())
                cloudBlocked = false
                _authState.value = AuthState.Authenticated(user.id, user.email ?: email.trim())
                Result.success(user.id)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { preferences.setEnabled(false); clearLocalSessionSafely() }
                _authState.value = AuthState.Unauthenticated
                throw cancelled
            } catch (failure: Exception) {
                preferences.setEnabled(false)
                clearLocalSessionSafely()
                val safe = mapSignInFailure(failure)
                _authState.value = AuthState.Error(safe.message.orEmpty())
                Result.failure(safe)
            }
        }
    }

    override suspend fun signUpOwner(email: String, password: String): Result<String> =
        Result.failure(AuthFailure(AuthFailureCode.SIGNUP_DISABLED))

    override suspend fun signOut(): Result<Unit> = withContext(Dispatchers.IO) {
        // This durable gate closes before waiting for an in-flight auth transition or network.
        cloudBlocked = true
        _authState.value = AuthState.Unauthenticated
        var gateFailure = false
        try { preferences.revoke() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { gateFailure = true }
        withContext(NonCancellable) {
            transition.withLock {
                supabaseClient?.auth?.stopAutoRefreshForCurrentSession()
                try {
                    withTimeoutOrNull(3_000) { supabaseClient?.auth?.signOut() }
                } catch (_: Exception) { /* Remote revocation is best effort; local cleanup is mandatory. */ }
                try {
                    clearLocalSession()
                    if (gateFailure) throw AuthFailure(AuthFailureCode.SECURE_STORAGE)
                    _authState.value = AuthState.Unauthenticated
                    Result.success(Unit)
                } catch (_: Exception) {
                    val safe = AuthFailure(AuthFailureCode.SECURE_STORAGE)
                    _authState.value = AuthState.Error(safe.message.orEmpty())
                    Result.failure(safe)
                }
            }
        }
    }

    override suspend fun refreshSession(): Result<Unit> = withContext(Dispatchers.IO) {
        transition.withLock {
            if (cloudBlocked || !preferences.enabled()) return@withLock Result.failure(AuthFailure(AuthFailureCode.SIGNED_OUT))
            val auth = supabaseClient?.auth
                ?: return@withLock Result.failure(AuthFailure(AuthFailureCode.NOT_CONFIGURED))
            try {
                auth.awaitInitialization()
                auth.refreshCurrentSession()
                val user = auth.currentUserOrNull() ?: throw AuthFailure(AuthFailureCode.REAUTHENTICATION_REQUIRED)
                val binding = ledgerPreferences.boundOwner()
                if (binding != null && binding != user.id) {
                    preferences.setEnabled(false)
                    clearLocalSession()
                    throw AuthFailure(AuthFailureCode.OWNER_MISMATCH)
                }
                if (!preferences.enabled()) throw AuthFailure(AuthFailureCode.SIGNED_OUT)
                _authState.value = AuthState.Authenticated(user.id, user.email.orEmpty())
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val isTerminalRevocation = when (failure) {
                    is AuthFailure -> failure.code in setOf(
                        AuthFailureCode.REAUTHENTICATION_REQUIRED,
                        AuthFailureCode.OWNER_MISMATCH,
                        AuthFailureCode.SECURE_STORAGE
                    )
                    is RestException -> failure.statusCode in setOf(400, 401, 403) ||
                        failure.error.contains("invalid_grant", ignoreCase = true) ||
                        (failure.message?.contains("invalid_grant", ignoreCase = true) == true)
                    else -> failure.message?.contains("invalid_grant", ignoreCase = true) == true
                }
                val safe = failure as? AuthFailure ?: AuthFailure(AuthFailureCode.REAUTHENTICATION_REQUIRED)
                if (isTerminalRevocation) {
                    _authState.value = AuthState.Error(safe.message.orEmpty())
                } else {
                    val (owner, email) = preferences.identity()
                    _authState.value = if (preferences.enabled() && owner != null) AuthState.Offline(owner, email.orEmpty())
                        else AuthState.Unauthenticated
                }
                Result.failure(safe)
            }
        }
    }

    private suspend fun clearLocalSession() {
        val auth = supabaseClient?.auth ?: return
        auth.stopAutoRefreshForCurrentSession()
        try { auth.clearSession() }
        finally { auth.sessionManager.deleteSession() }
    }

    private suspend fun clearLocalSessionSafely() {
        try { clearLocalSession() } catch (_: Exception) { /* Authorization gate remains closed. */ }
    }

    private fun mapSignInFailure(failure: Exception): AuthFailure {
        if (failure is AuthFailure) return failure
        val chain = generateSequence<Throwable>(failure) { it.cause }.toList()
        val retryException = chain.filterIsInstance<HttpRetryException>().firstOrNull()
        if (retryException != null) {
            return AuthFailure(
                if (retryException.responseCode() in setOf(400, 401, 422)) {
                    AuthFailureCode.INVALID_CREDENTIALS
                } else {
                    AuthFailureCode.SIGN_IN_FAILED
                }
            )
        }
        if (chain.any { it is IOException || it is HttpRequestException }) {
            return AuthFailure(AuthFailureCode.NETWORK_ERROR)
        }
        if (failure is RestException) {
            val isInvalidCreds = failure.statusCode in setOf(400, 401, 422) ||
                failure.error.contains("invalid_grant", ignoreCase = true) ||
                failure.error.contains("invalid_credentials", ignoreCase = true)
            return AuthFailure(
                if (isInvalidCreds) AuthFailureCode.INVALID_CREDENTIALS else AuthFailureCode.SIGN_IN_FAILED
            )
        }
        return AuthFailure(AuthFailureCode.SIGN_IN_FAILED)
    }
}
