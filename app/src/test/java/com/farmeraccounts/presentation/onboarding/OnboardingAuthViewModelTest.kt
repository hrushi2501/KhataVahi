package com.farmeraccounts.presentation.onboarding

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.test.core.app.ApplicationProvider
import com.farmeraccounts.core.di.DefaultAppContainer
import com.farmeraccounts.core.network.OwnerAuthPreferences
import com.farmeraccounts.data.sync.CloudSyncGateway
import com.farmeraccounts.data.sync.SyncManager
import com.farmeraccounts.data.sync.SyncResult
import com.farmeraccounts.data.sync.SyncStatus
import com.farmeraccounts.domain.repository.AuthFailure
import com.farmeraccounts.domain.repository.AuthFailureCode
import com.farmeraccounts.domain.repository.AuthRepository
import com.farmeraccounts.domain.repository.AuthState
import com.farmeraccounts.presentation.base.ViewModelFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OnboardingAuthViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var ownerAuthPreferences: OwnerAuthPreferences
    private lateinit var fakeAuthRepository: FakeAuthRepository
    private lateinit var fakeSyncGateway: FakeSyncGateway
    private var networkAvailable = true

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = Files.createTempDirectory("onboarding-vm-test").toFile()
        val store = PreferenceDataStoreFactory.create { File(dir, "owner_auth.preferences_pb") }
        ownerAuthPreferences = OwnerAuthPreferences(context, store)
        fakeAuthRepository = FakeAuthRepository()
        fakeSyncGateway = FakeSyncGateway()
        networkAvailable = true
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(savedStateHandle: SavedStateHandle = SavedStateHandle()): OnboardingAuthViewModel {
        return OnboardingAuthViewModel(
            authRepository = fakeAuthRepository,
            syncGateway = fakeSyncGateway,
            ownerAuthPreferences = ownerAuthPreferences,
            savedStateHandle = savedStateHandle,
            isNetworkAvailable = { networkAvailable }
        )
    }

    @Test
    fun `validation rejects empty both, invalid email, and blank password without calling auth or sync`() = runTest(dispatcher) {
        val vm = createViewModel()

        vm.submitSignIn("", "")
        assertEquals(OnboardingErrorType.VALIDATION_BOTH, vm.uiState.value.errorType)

        vm.submitSignIn("not-an-email", "secret123")
        assertEquals(OnboardingErrorType.VALIDATION_EMAIL, vm.uiState.value.errorType)

        vm.submitSignIn("farmer@example.com", "   ")
        assertEquals(OnboardingErrorType.VALIDATION_PASSWORD, vm.uiState.value.errorType)

        assertEquals(0, fakeAuthRepository.signInCalls)
        assertEquals(0, fakeSyncGateway.syncCalls)
        assertFalse(ownerAuthPreferences.isOnboardingCompleted())
    }

    @Test
    fun `offline pre-check emits OFFLINE without calling authRepository`() = runTest(dispatcher) {
        networkAvailable = false
        val vm = createViewModel()

        vm.submitSignIn("farmer@example.com", "secret123")

        assertEquals(OnboardingErrorType.OFFLINE, vm.uiState.value.errorType)
        assertEquals(0, fakeAuthRepository.signInCalls)
        assertEquals(0, fakeSyncGateway.syncCalls)
        assertFalse(ownerAuthPreferences.isOnboardingCompleted())
    }

    @Test
    fun `auth failure codes map to deterministic OnboardingErrorType without completing onboarding`() = runTest(dispatcher) {
        val cases = listOf(
            AuthFailureCode.INVALID_CREDENTIALS to OnboardingErrorType.AUTHENTICATION,
            AuthFailureCode.SIGN_IN_FAILED to OnboardingErrorType.AUTHENTICATION,
            AuthFailureCode.NETWORK_ERROR to OnboardingErrorType.OFFLINE,
            AuthFailureCode.NOT_CONFIGURED to OnboardingErrorType.NOT_CONFIGURED,
            AuthFailureCode.OWNER_MISMATCH to OnboardingErrorType.OWNER_MISMATCH
        )

        for ((code, expectedError) in cases) {
            fakeAuthRepository = FakeAuthRepository().apply {
                nextResult = Result.failure(AuthFailure(code))
            }
            val vm = createViewModel()
            vm.submitSignIn("farmer@example.com", "secret123")
            runCurrent()

            assertEquals("Expected $expectedError for $code", expectedError, vm.uiState.value.errorType)
            assertFalse(vm.uiState.value.signInSucceeded)
            assertEquals(0, fakeSyncGateway.syncCalls)
            assertFalse(ownerAuthPreferences.isOnboardingCompleted())
        }
    }

    @Test
    fun `successful signIn transitions through RestoringAccounts, marks onboarding complete, and emits NavigateToHome once`() = runTest(dispatcher) {
        val authGate = CompletableDeferred<Unit>()
        val syncGate = CompletableDeferred<Unit>()
        fakeAuthRepository.gate = authGate
        fakeSyncGateway.gate = syncGate

        val vm = createViewModel()
        val navEvents = mutableListOf<OnboardingNavEvent>()
        val firstNav = CompletableDeferred<Unit>()
        val collectJob = launch {
            vm.navEvents.collect {
                navEvents.add(it)
                firstNav.complete(Unit)
            }
        }

        vm.submitSignIn("  farmer@example.com  ", "secret123")
        assertEquals(OnboardingPhase.SigningIn, vm.uiState.value.phase)
        assertTrue(vm.uiState.value.isLoading)

        // Duplicate tap while SigningIn is ignored
        vm.submitSignIn("  farmer@example.com  ", "secret123")
        runCurrent()
        assertEquals(1, fakeAuthRepository.signInCalls)
        assertEquals("farmer@example.com", fakeAuthRepository.lastEmail)

        authGate.complete(Unit)
        runCurrent()
        assertEquals(OnboardingPhase.RestoringAccounts, vm.uiState.value.phase)
        assertTrue(vm.uiState.value.isRestoringAccounts)
        assertTrue(vm.uiState.value.signInSucceeded)
        assertEquals(1, fakeSyncGateway.syncCalls)
        assertEquals(true, fakeSyncGateway.lastRefreshCloud)

        syncGate.complete(Unit)
        firstNav.await()
        runCurrent()

        assertTrue(ownerAuthPreferences.isOnboardingCompleted())
        assertEquals(listOf(OnboardingNavEvent.NavigateToHome), navEvents)
        assertFalse(vm.uiState.value.isLoading)

        // Further submit after completed navigation is ignored
        vm.submitSignIn("farmer@example.com", "secret123")
        runCurrent()
        assertEquals(1, fakeAuthRepository.signInCalls)
        assertEquals(1, fakeSyncGateway.syncCalls)
        assertEquals(1, navEvents.size)

        collectJob.cancel()
    }

    @Test
    fun `ADOPTION_REVIEW_REQUIRED marks onboarding complete and navigates to Home`() = runTest(dispatcher) {
        fakeSyncGateway.nextResult = SyncResult(
            isSuccess = false,
            shouldRetry = false,
            summary = SyncManager.ADOPTION_REVIEW_REQUIRED
        )
        val vm = createViewModel()
        val navEvents = mutableListOf<OnboardingNavEvent>()
        val firstNav = CompletableDeferred<Unit>()
        val collectJob = launch {
            vm.navEvents.collect {
                navEvents.add(it)
                firstNav.complete(Unit)
            }
        }

        vm.submitSignIn("farmer@example.com", "secret123")
        firstNav.await()
        runCurrent()

        assertTrue(ownerAuthPreferences.isOnboardingCompleted())
        assertEquals(listOf(OnboardingNavEvent.NavigateToHome), navEvents)
        collectJob.cancel()
    }

    @Test
    fun `sync failures block onboarding completion and navigation`() = runTest(dispatcher) {
        val vm = createViewModel()
        val navEvents = mutableListOf<OnboardingNavEvent>()
        val collectJob = launch { vm.navEvents.collect { navEvents.add(it) } }

        // DATA_FETCH failure
        fakeSyncGateway.nextResult = SyncResult(isSuccess = false, shouldRetry = true, summary = "Server 500")
        vm.submitSignIn("farmer@example.com", "secret123")
        advanceUntilIdle()
        assertEquals(OnboardingErrorType.DATA_FETCH, vm.uiState.value.errorType)
        assertTrue(vm.uiState.value.signInSucceeded)
        assertFalse(ownerAuthPreferences.isOnboardingCompleted())
        assertTrue(navEvents.isEmpty())

        // OFFLINE failure during retry
        fakeSyncGateway.nextResult = SyncResult(isSuccess = false, shouldRetry = true, summary = "Offline")
        vm.retry()
        advanceUntilIdle()
        assertEquals(OnboardingErrorType.OFFLINE, vm.uiState.value.errorType)
        assertTrue(vm.uiState.value.signInSucceeded)
        assertFalse(ownerAuthPreferences.isOnboardingCompleted())
        assertTrue(navEvents.isEmpty())

        // Unauthenticated sync failure resets signInSucceeded
        fakeSyncGateway.nextResult = SyncResult(isSuccess = false, shouldRetry = false, summary = "User unauthenticated")
        vm.retry()
        advanceUntilIdle()
        assertEquals(OnboardingErrorType.AUTHENTICATION, vm.uiState.value.errorType)
        assertFalse(vm.uiState.value.signInSucceeded)
        assertFalse(ownerAuthPreferences.isOnboardingCompleted())
        assertTrue(navEvents.isEmpty())

        collectJob.cancel()
    }

    @Test
    fun `retry skips re-auth when signInSucceeded is true for same trimmed email, and resets when email changes`() = runTest(dispatcher) {
        fakeSyncGateway.nextResult = SyncResult(isSuccess = false, shouldRetry = true, summary = "Timeout")
        val vm = createViewModel()

        vm.submitSignIn("farmer@example.com", "secret123")
        advanceUntilIdle()
        assertEquals(1, fakeAuthRepository.signInCalls)
        assertEquals(1, fakeSyncGateway.syncCalls)
        assertEquals(OnboardingErrorType.DATA_FETCH, vm.uiState.value.errorType)

        // Retry with same email skips authRepository.signIn
        fakeSyncGateway.nextResult = SyncResult(isSuccess = true, shouldRetry = false, summary = "Restored")
        val firstNav = CompletableDeferred<Unit>()
        val collectJob = launch {
            vm.navEvents.collect {
                firstNav.complete(Unit)
            }
        }
        vm.retry()
        firstNav.await()
        runCurrent()
        assertEquals(1, fakeAuthRepository.signInCalls)
        assertEquals(2, fakeSyncGateway.syncCalls)
        assertTrue(ownerAuthPreferences.isOnboardingCompleted())
        collectJob.cancel()

        // Changing email on another instance resets signInSucceeded
        fakeSyncGateway.nextResult = SyncResult(isSuccess = false, shouldRetry = true, summary = "Timeout")
        val vm2 = createViewModel()
        vm2.submitSignIn("farmer@example.com", "secret123")
        advanceUntilIdle()
        assertTrue(vm2.uiState.value.signInSucceeded)

        vm2.onEmailChanged("other@example.com")
        assertFalse(vm2.uiState.value.signInSucceeded)
        assertNull(vm2.uiState.value.errorType)

        vm2.submitSignIn("other@example.com", "secret123")
        advanceUntilIdle()
        assertEquals(3, fakeAuthRepository.signInCalls)
    }

    @Test
    fun `SavedStateHandle restores email, errorType, and signInSucceeded without storing password`() = runTest(dispatcher) {
        val savedStateHandle = SavedStateHandle()
        fakeSyncGateway.nextResult = SyncResult(isSuccess = false, shouldRetry = true, summary = "Cloud error")

        val vm1 = createViewModel(savedStateHandle)
        vm1.onEmailChanged("farmer@example.com")
        vm1.onPasswordChanged("super-secret-password")
        vm1.submitSignIn()
        advanceUntilIdle()

        assertEquals(OnboardingErrorType.DATA_FETCH, vm1.uiState.value.errorType)
        assertTrue(vm1.uiState.value.signInSucceeded)
        assertEquals("farmer@example.com", savedStateHandle.get<String>(OnboardingAuthViewModel.KEY_EMAIL))
        assertEquals("DATA_FETCH", savedStateHandle.get<String>(OnboardingAuthViewModel.KEY_ERROR_TYPE))
        assertEquals(true, savedStateHandle.get<Boolean>(OnboardingAuthViewModel.KEY_SIGN_IN_SUCCEEDED))
        assertEquals("farmer@example.com", savedStateHandle.get<String>(OnboardingAuthViewModel.KEY_SIGNED_IN_EMAIL))

        // Raw password must never be stored in SavedStateHandle
        for (key in savedStateHandle.keys()) {
            assertFalse("Password key must not exist", key.contains("password", ignoreCase = true))
            val value = savedStateHandle.get<Any?>(key)
            assertFalse("Password value must not be stored", value?.toString()?.contains("super-secret-password") == true)
        }

        // Recreate VM from SavedStateHandle (simulates process death / rotation)
        val vm2 = createViewModel(savedStateHandle)
        assertEquals("farmer@example.com", vm2.uiState.value.email)
        assertEquals("", vm2.uiState.value.password)
        assertEquals(OnboardingErrorType.DATA_FETCH, vm2.uiState.value.errorType)
        assertTrue(vm2.uiState.value.signInSucceeded)

        // View-restoration callback with identical text does not wipe restored error
        vm2.onEmailChanged("farmer@example.com")
        vm2.onPasswordChanged("")
        assertEquals(OnboardingErrorType.DATA_FETCH, vm2.uiState.value.errorType)

        // Retry after process death skips re-auth and completes onboarding without requiring password re-entry
        fakeAuthRepository.signInCalls = 0
        fakeSyncGateway.nextResult = SyncResult(isSuccess = true, shouldRetry = false, summary = "OK")
        val navEvents = mutableListOf<OnboardingNavEvent>()
        val firstNav = CompletableDeferred<Unit>()
        val collectJob = launch {
            vm2.navEvents.collect {
                navEvents.add(it)
                firstNav.complete(Unit)
            }
        }

        vm2.retry()
        firstNav.await()
        runCurrent()

        assertEquals(0, fakeAuthRepository.signInCalls)
        assertTrue(ownerAuthPreferences.isOnboardingCompleted())
        assertEquals(listOf(OnboardingNavEvent.NavigateToHome), navEvents)
        collectJob.cancel()
    }

    @Test
    fun `ViewModelFactory creates OnboardingAuthViewModel with CreationExtras and CreationExtras Empty fallback`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val container = DefaultAppContainer(context)
        val factory = ViewModelFactory(container)

        val vmDirect = factory.create(OnboardingAuthViewModel::class.java)
        val vmEmptyExtras = factory.create(OnboardingAuthViewModel::class.java, CreationExtras.Empty)
        assertNotNull(vmDirect)
        assertNotNull(vmEmptyExtras)

        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val vmWithRegistry = ViewModelProvider(activity, factory)[OnboardingAuthViewModel::class.java]
        vmWithRegistry.onEmailChanged("factory@example.com")
        assertEquals("factory@example.com", vmWithRegistry.uiState.value.email)
    }

    @Test
    fun `network drop after signIn emits OFFLINE without calling sync, and retry once back online skips re-auth`() = runTest(dispatcher) {
        val authGate = CompletableDeferred<Unit>()
        fakeAuthRepository.gate = authGate
        val vm = createViewModel()

        vm.submitSignIn("farmer@example.com", "secret123")
        runCurrent()
        assertEquals(OnboardingPhase.SigningIn, vm.uiState.value.phase)

        // Network drops right before sync phase begins
        networkAvailable = false
        authGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(OnboardingErrorType.OFFLINE, vm.uiState.value.errorType)
        assertTrue(vm.uiState.value.signInSucceeded)
        assertEquals(1, fakeAuthRepository.signInCalls)
        assertEquals(0, fakeSyncGateway.syncCalls)
        assertFalse(ownerAuthPreferences.isOnboardingCompleted())

        // Back online -> retry skips re-auth
        networkAvailable = true
        val navEvents = mutableListOf<OnboardingNavEvent>()
        val firstNav = CompletableDeferred<Unit>()
        val collectJob = launch {
            vm.navEvents.collect {
                navEvents.add(it)
                firstNav.complete(Unit)
            }
        }
        vm.retry()
        firstNav.await()
        runCurrent()

        assertEquals(1, fakeAuthRepository.signInCalls)
        assertEquals(1, fakeSyncGateway.syncCalls)
        assertTrue(ownerAuthPreferences.isOnboardingCompleted())
        assertEquals(listOf(OnboardingNavEvent.NavigateToHome), navEvents)
        collectJob.cancel()
    }

    @Test
    fun `unexpected exception in syncGateway maps to DATA_FETCH while keeping signInSucceeded`() = runTest(dispatcher) {
        fakeSyncGateway.throwError = IllegalStateException("Unexpected worker crash")
        val vm = createViewModel()

        vm.submitSignIn("farmer@example.com", "secret123")
        advanceUntilIdle()

        assertEquals(OnboardingErrorType.DATA_FETCH, vm.uiState.value.errorType)
        assertTrue(vm.uiState.value.signInSucceeded)
        assertFalse(ownerAuthPreferences.isOnboardingCompleted())
    }

    @Test
    fun `changing email directly in submitSignIn after signInSucceeded forces re-authentication`() = runTest(dispatcher) {
        fakeSyncGateway.nextResult = SyncResult(isSuccess = false, shouldRetry = true, summary = "Timeout")
        val vm = createViewModel()

        vm.submitSignIn("farmer@example.com", "secret123")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.signInSucceeded)
        assertEquals(1, fakeAuthRepository.signInCalls)

        fakeSyncGateway.nextResult = SyncResult(isSuccess = true, shouldRetry = false, summary = "OK")
        val firstNav = CompletableDeferred<Unit>()
        val collectJob = launch {
            vm.navEvents.collect {
                firstNav.complete(Unit)
            }
        }
        vm.submitSignIn("different@example.com", "newpass123")
        firstNav.await()
        runCurrent()

        assertEquals(2, fakeAuthRepository.signInCalls)
        assertEquals("different@example.com", fakeAuthRepository.lastEmail)
        assertTrue(ownerAuthPreferences.isOnboardingCompleted())
        collectJob.cancel()
    }

    private class FakeAuthRepository : AuthRepository {
        private val _authState = MutableStateFlow<AuthState>(AuthState.Unauthenticated)
        override val authState: StateFlow<AuthState> = _authState.asStateFlow()

        var signInCalls = 0
        var lastEmail: String? = null
        var nextResult: Result<String> = Result.success("owner-1")
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun getOwnerId(): String? = (_authState.value as? AuthState.Authenticated)?.userId

        override suspend fun signIn(email: String, password: String): Result<String> {
            signInCalls++
            lastEmail = email
            gate?.await()
            if (nextResult.isSuccess) {
                _authState.value = AuthState.Authenticated("owner-1", email)
            } else {
                val msg = nextResult.exceptionOrNull()?.message.orEmpty()
                _authState.value = AuthState.Error(msg)
            }
            return nextResult
        }

        override suspend fun signUpOwner(email: String, password: String): Result<String> =
            Result.failure(AuthFailure(AuthFailureCode.SIGNUP_DISABLED))

        override suspend fun signOut(): Result<Unit> = Result.success(Unit)
        override suspend fun refreshSession(): Result<Unit> = Result.success(Unit)
    }

    private class FakeSyncGateway : CloudSyncGateway {
        private val _syncStatus = MutableStateFlow<SyncStatus>(SyncStatus.Idle(0L, 0))
        override val syncStatus: StateFlow<SyncStatus> = _syncStatus.asStateFlow()

        var syncCalls = 0
        var lastRefreshCloud: Boolean? = null
        var nextResult = SyncResult(isSuccess = true, shouldRetry = false, summary = "OK")
        var throwError: Throwable? = null
        var gate: CompletableDeferred<Unit>? = null

        override fun triggerOneTimeSync(refreshCloud: Boolean) = Unit

        override suspend fun triggerOneTimeSyncAndAwait(refreshCloud: Boolean): SyncResult {
            syncCalls++
            lastRefreshCloud = refreshCloud
            gate?.await()
            throwError?.let { throw it }
            return nextResult
        }
    }
}
