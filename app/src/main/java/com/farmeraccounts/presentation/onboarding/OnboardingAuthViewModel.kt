package com.farmeraccounts.presentation.onboarding

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.farmeraccounts.core.network.OwnerAuthPreferences
import com.farmeraccounts.data.sync.CloudSyncGateway
import com.farmeraccounts.data.sync.SyncManager
import com.farmeraccounts.domain.repository.AuthFailure
import com.farmeraccounts.domain.repository.AuthFailureCode
import com.farmeraccounts.domain.repository.AuthRepository
import com.farmeraccounts.domain.repository.AuthState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

enum class OnboardingErrorType {
    VALIDATION_EMAIL,
    VALIDATION_PASSWORD,
    VALIDATION_BOTH,
    AUTHENTICATION,
    OFFLINE,
    DATA_FETCH,
    NOT_CONFIGURED,
    OWNER_MISMATCH
}

sealed class OnboardingPhase {
    data object Idle : OnboardingPhase()
    data object SigningIn : OnboardingPhase()
    data object RestoringAccounts : OnboardingPhase()
    data class Error(val type: OnboardingErrorType) : OnboardingPhase()
}

data class OnboardingAuthUiState(
    val email: String = "",
    val password: String = "",
    val phase: OnboardingPhase = OnboardingPhase.Idle,
    val signInSucceeded: Boolean = false
) {
    val isLoading: Boolean
        get() = phase is OnboardingPhase.SigningIn || phase is OnboardingPhase.RestoringAccounts

    val isRestoringAccounts: Boolean
        get() = phase is OnboardingPhase.RestoringAccounts

    val errorType: OnboardingErrorType?
        get() = (phase as? OnboardingPhase.Error)?.type
}

sealed class OnboardingNavEvent {
    data object NavigateToHome : OnboardingNavEvent()
}

class OnboardingAuthViewModel(
    private val authRepository: AuthRepository,
    private val syncGateway: CloudSyncGateway,
    private val ownerAuthPreferences: OwnerAuthPreferences,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val isNetworkAvailable: () -> Boolean = { true }
) : ViewModel() {

    private var signedInEmail: String? = savedStateHandle.get<String>(KEY_SIGNED_IN_EMAIL)
    private var hasCompletedNavigation: Boolean = false

    private val _uiState = MutableStateFlow(restoreInitialState())
    val uiState: StateFlow<OnboardingAuthUiState> = _uiState.asStateFlow()

    private val _navEvents = Channel<OnboardingNavEvent>(Channel.BUFFERED)
    val navEvents: Flow<OnboardingNavEvent> = _navEvents.receiveAsFlow()

    private fun restoreInitialState(): OnboardingAuthUiState {
        val savedEmail = savedStateHandle.get<String>(KEY_EMAIL).orEmpty()
        val savedSignInSucceeded = savedStateHandle.get<Boolean>(KEY_SIGN_IN_SUCCEEDED) ?: false
        val savedError = savedStateHandle.get<String>(KEY_ERROR_TYPE)?.let { errorName ->
            OnboardingErrorType.entries.firstOrNull { it.name == errorName }
        }
        val phase = if (savedError != null) OnboardingPhase.Error(savedError) else OnboardingPhase.Idle
        return OnboardingAuthUiState(
            email = savedEmail,
            password = "",
            phase = phase,
            signInSucceeded = savedSignInSucceeded
        )
    }

    fun onEmailChanged(email: String) {
        val current = _uiState.value
        if (email == current.email) return

        savedStateHandle[KEY_EMAIL] = email
        val matchesSignedIn = current.signInSucceeded && signedInEmail != null && email.trim() == signedInEmail
        if (!matchesSignedIn && current.signInSucceeded) {
            clearSignInCheckpoint()
        }
        val nextPhase = if (current.phase is OnboardingPhase.Error) {
            savedStateHandle[KEY_ERROR_TYPE] = null
            OnboardingPhase.Idle
        } else {
            current.phase
        }
        _uiState.value = current.copy(
            email = email,
            phase = nextPhase,
            signInSucceeded = matchesSignedIn
        )
    }

    fun onPasswordChanged(password: String) {
        val current = _uiState.value
        if (password == current.password) return

        val nextPhase = if (current.phase is OnboardingPhase.Error) {
            savedStateHandle[KEY_ERROR_TYPE] = null
            OnboardingPhase.Idle
        } else {
            current.phase
        }
        _uiState.value = current.copy(
            password = password,
            phase = nextPhase
        )
    }

    fun retry() {
        val current = _uiState.value
        submitSignIn(current.email, current.password)
    }

    fun submitSignIn(
        email: String = _uiState.value.email,
        password: String = _uiState.value.password
    ) {
        val current = _uiState.value
        if (current.isLoading || hasCompletedNavigation) return

        savedStateHandle[KEY_EMAIL] = email
        val trimmedEmail = email.trim()
        val canSkipReAuth = current.signInSucceeded && signedInEmail != null && trimmedEmail == signedInEmail
        if (!canSkipReAuth && current.signInSucceeded) {
            clearSignInCheckpoint()
        }

        val isEmailValid = EMAIL_REGEX.matches(trimmedEmail)
        val isPasswordValid = canSkipReAuth || password.isNotBlank()

        when {
            !isEmailValid && !isPasswordValid -> {
                emitError(OnboardingErrorType.VALIDATION_BOTH, email, password, canSkipReAuth)
                return
            }
            !isEmailValid -> {
                emitError(OnboardingErrorType.VALIDATION_EMAIL, email, password, canSkipReAuth)
                return
            }
            !isPasswordValid -> {
                emitError(OnboardingErrorType.VALIDATION_PASSWORD, email, password, canSkipReAuth)
                return
            }
        }

        if (!isNetworkAvailable()) {
            emitError(OnboardingErrorType.OFFLINE, email, password, canSkipReAuth)
            return
        }

        savedStateHandle[KEY_ERROR_TYPE] = null
        _uiState.value = OnboardingAuthUiState(
            email = email,
            password = password,
            phase = if (canSkipReAuth) OnboardingPhase.RestoringAccounts else OnboardingPhase.SigningIn,
            signInSucceeded = canSkipReAuth
        )

        viewModelScope.launch {
            if (!canSkipReAuth) {
                val authResult = try {
                    authRepository.signIn(trimmedEmail, password)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    Result.failure(error)
                }

                if (authResult.isFailure) {
                    val mapped = mapAuthFailure(authResult.exceptionOrNull())
                    emitError(mapped, email, password, signInSucceeded = false)
                    return@launch
                }

                signedInEmail = trimmedEmail
                savedStateHandle[KEY_SIGN_IN_SUCCEEDED] = true
                savedStateHandle[KEY_SIGNED_IN_EMAIL] = trimmedEmail
                _uiState.value = _uiState.value.copy(signInSucceeded = true)
            }

            if (!isNetworkAvailable()) {
                emitError(OnboardingErrorType.OFFLINE, email, password, signInSucceeded = true)
                return@launch
            }

            _uiState.value = _uiState.value.copy(phase = OnboardingPhase.RestoringAccounts)

            val syncResult = try {
                syncGateway.triggerOneTimeSyncAndAwait(refreshCloud = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                val errorType = if (!isNetworkAvailable()) {
                    OnboardingErrorType.OFFLINE
                } else {
                    OnboardingErrorType.DATA_FETCH
                }
                emitError(errorType, email, password, signInSucceeded = true)
                return@launch
            }

            if (syncResult.isSuccess || syncResult.summary == SyncManager.ADOPTION_REVIEW_REQUIRED) {
                ownerAuthPreferences.markOnboardingCompleted()
                savedStateHandle[KEY_ERROR_TYPE] = null
                hasCompletedNavigation = true
                _uiState.value = _uiState.value.copy(phase = OnboardingPhase.Idle, signInSucceeded = true)
                _navEvents.send(OnboardingNavEvent.NavigateToHome)
            } else {
                val mappedError = mapSyncFailure(syncResult.summary)
                val keepSignIn = mappedError != OnboardingErrorType.AUTHENTICATION
                if (!keepSignIn) {
                    clearSignInCheckpoint()
                }
                emitError(mappedError, email, password, signInSucceeded = keepSignIn)
            }
        }
    }

    private fun mapAuthFailure(error: Throwable?): OnboardingErrorType {
        return when ((error as? AuthFailure)?.code) {
            AuthFailureCode.NETWORK_ERROR -> OnboardingErrorType.OFFLINE
            AuthFailureCode.NOT_CONFIGURED -> OnboardingErrorType.NOT_CONFIGURED
            AuthFailureCode.OWNER_MISMATCH -> OnboardingErrorType.OWNER_MISMATCH
            AuthFailureCode.INVALID_CREDENTIALS,
            AuthFailureCode.SIGN_IN_FAILED,
            AuthFailureCode.SIGNED_OUT,
            AuthFailureCode.SECURE_STORAGE,
            AuthFailureCode.REAUTHENTICATION_REQUIRED,
            AuthFailureCode.SIGNUP_DISABLED,
            null -> if (!isNetworkAvailable()) OnboardingErrorType.OFFLINE else OnboardingErrorType.AUTHENTICATION
        }
    }

    private fun mapSyncFailure(summary: String): OnboardingErrorType {
        return when {
            !isNetworkAvailable() ||
                summary.contains("Offline", ignoreCase = true) ||
                summary.contains("Session refresh unavailable", ignoreCase = true) ->
                OnboardingErrorType.OFFLINE

            authRepository.authState.value is AuthState.Error ||
                summary.contains("unauthenticated", ignoreCase = true) ||
                summary.contains("Owner mismatch", ignoreCase = true) ->
                OnboardingErrorType.AUTHENTICATION

            else -> OnboardingErrorType.DATA_FETCH
        }
    }

    private fun emitError(
        type: OnboardingErrorType,
        email: String,
        password: String,
        signInSucceeded: Boolean
    ) {
        savedStateHandle[KEY_ERROR_TYPE] = type.name
        _uiState.value = OnboardingAuthUiState(
            email = email,
            password = password,
            phase = OnboardingPhase.Error(type),
            signInSucceeded = signInSucceeded
        )
    }

    private fun clearSignInCheckpoint() {
        signedInEmail = null
        savedStateHandle[KEY_SIGN_IN_SUCCEEDED] = false
        savedStateHandle[KEY_SIGNED_IN_EMAIL] = null
    }

    companion object {
        const val KEY_EMAIL = "onboarding_email"
        const val KEY_ERROR_TYPE = "onboarding_error_type"
        const val KEY_SIGN_IN_SUCCEEDED = "onboarding_sign_in_succeeded"
        const val KEY_SIGNED_IN_EMAIL = "onboarding_signed_in_email"

        private val EMAIL_REGEX = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    }
}
