package com.farmeraccounts.domain.repository

import kotlinx.coroutines.flow.StateFlow

sealed class AuthState {
    object Unauthenticated : AuthState()
    data class Authenticated(val userId: String, val email: String) : AuthState()
    data class Offline(val cachedUserId: String, val email: String) : AuthState()
    data class Error(val message: String) : AuthState()
}

/**
 * Dedicated Owner Authentication contract per project specifications:
 * - Single-owner model
 * - Encrypted app-private session persistence; cached identity is not authorization
 * - Seamless offline startup (never blocks local application)
 * - Automatic token refresh with graceful offline fallback
 */
interface AuthRepository {
    val authState: StateFlow<AuthState>
    suspend fun getOwnerId(): String?
    suspend fun isCloudAuthorized(ownerId: String): Boolean =
        getOwnerId() == ownerId && authState.value is AuthState.Authenticated
    suspend fun signIn(email: String, password: String): Result<String>
    suspend fun signUpOwner(email: String, password: String): Result<String>
    suspend fun signOut(): Result<Unit>
    suspend fun refreshSession(): Result<Unit>
}


/** Safe categories only: provider responses and credentials never reach the UI. */
enum class AuthFailureCode {
    NOT_CONFIGURED, SIGN_IN_FAILED, INVALID_CREDENTIALS, NETWORK_ERROR,
    OWNER_MISMATCH, SECURE_STORAGE, REAUTHENTICATION_REQUIRED, SIGNED_OUT, SIGNUP_DISABLED
}

class AuthFailure(val code: AuthFailureCode) : IllegalStateException(when (code) {
    AuthFailureCode.NOT_CONFIGURED -> "Cloud access is not configured"
    AuthFailureCode.SIGN_IN_FAILED -> "Could not sign in. Check your details and connection"
    AuthFailureCode.INVALID_CREDENTIALS -> "Invalid email or password"
    AuthFailureCode.NETWORK_ERROR -> "Could not connect. Check your internet connection"
    AuthFailureCode.OWNER_MISMATCH -> "Sign in with this ledger's owner"
    AuthFailureCode.SECURE_STORAGE -> "Secure sign-in storage is unavailable. Sign in again"
    AuthFailureCode.REAUTHENTICATION_REQUIRED -> "Sign in again to synchronize"
    AuthFailureCode.SIGNED_OUT -> "Signed out on this device"
    AuthFailureCode.SIGNUP_DISABLED -> "Owner accounts are provisioned privately"
})
