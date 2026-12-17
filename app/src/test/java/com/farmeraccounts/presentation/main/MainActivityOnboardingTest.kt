package com.farmeraccounts.presentation.main

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.R
import com.farmeraccounts.core.di.AppContainer
import com.farmeraccounts.core.network.OwnerAuthPreferences
import com.farmeraccounts.data.local.preferences.LanguagePreferences
import com.farmeraccounts.data.sync.SyncManager
import com.farmeraccounts.data.sync.SyncWorker
import com.farmeraccounts.domain.repository.AuthFailure
import com.farmeraccounts.domain.repository.AuthFailureCode
import com.farmeraccounts.domain.repository.AuthRepository
import com.farmeraccounts.domain.repository.AuthState
import com.farmeraccounts.presentation.home.HomeFragment
import com.farmeraccounts.presentation.onboarding.OnboardingAuthFragment
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityOnboardingTest {

    private lateinit var app: FarmerAccountsApp
    private lateinit var originalContainer: AppContainer
    private lateinit var ownerAuthPreferences: OwnerAuthPreferences
    private lateinit var languagePreferences: LanguagePreferences

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        originalContainer = app.container
        val tempDir = Files.createTempDirectory("main-activity-onboarding-test").toFile()
        ownerAuthPreferences = OwnerAuthPreferences(
            app,
            PreferenceDataStoreFactory.create { File(tempDir, "owner_auth.preferences_pb") }
        )
        languagePreferences = LanguagePreferences(
            app,
            PreferenceDataStoreFactory.create { File(tempDir, "language.preferences_pb") }
        )
        setAppContainer(
            app,
            object : AppContainer by originalContainer {
                override val ownerAuthPreferences: OwnerAuthPreferences = this@MainActivityOnboardingTest.ownerAuthPreferences
                override val languagePreferences: LanguagePreferences = this@MainActivityOnboardingTest.languagePreferences
            }
        )
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
    }

    @After
    fun tearDown() {
        setAppContainer(app, originalContainer)
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
    }

    @Test
    fun `first launch opens OnboardingAuthFragment hides chrome and provides no skip or back escape`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        val currentFragment = activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer)
        assertTrue(currentFragment is OnboardingAuthFragment)
        assertEquals(0, activity.supportFragmentManager.backStackEntryCount)

        val topAppBar = activity.findViewById<MaterialToolbar>(R.id.topAppBar)
        val topDivider = activity.findViewById<View>(R.id.topDivider)
        val bottomDivider = activity.findViewById<View>(R.id.bottomDivider)
        val bottomNav = activity.findViewById<BottomNavigationView>(R.id.bottomNav)

        assertEquals(View.GONE, topAppBar.visibility)
        assertEquals(View.GONE, topDivider.visibility)
        assertEquals(View.GONE, bottomDivider.visibility)
        assertEquals(View.GONE, bottomNav.visibility)
        assertNull(topAppBar.navigationIcon)

        val allButtons = collectButtons(currentFragment!!.requireView())
        val buttonTexts = allButtons.mapNotNull { it.text?.toString()?.lowercase() }
        assertTrue(
            "Onboarding must not contain any skip or continue-offline button, found: $buttonTexts",
            buttonTexts.none { text ->
                text.contains("skip") || text.contains("offline") || text.contains("later") ||
                    text.contains("છોડો") || text.contains("ઓફલાઇન")
            }
        )

        activity.onBackPressedDispatcher.onBackPressed()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is HomeFragment)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `onboarding completed bypasses OnboardingAuthFragment even when offline`() {
        runBlocking {
            ownerAuthPreferences.markOnboardingCompleted()
        }
        val connectivityManager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        Shadows.shadowOf(connectivityManager).setActiveNetworkInfo(null)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        assertTrue(activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is HomeFragment)
        assertEquals(View.VISIBLE, activity.findViewById<BottomNavigationView>(R.id.bottomNav).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<MaterialToolbar>(R.id.topAppBar).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.topDivider).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.bottomDivider).visibility)
    }

    @Test
    fun `existing owner identity bypasses OnboardingAuthFragment for upgrade compatibility`() {
        runBlocking {
            ownerAuthPreferences.rememberIdentity("owner-123", "farmer@example.com")
        }

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        assertTrue(activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is HomeFragment)
        assertEquals(View.VISIBLE, activity.findViewById<BottomNavigationView>(R.id.bottomNav).visibility)
    }

    @Test
    fun `navigateToHomeAfterOnboarding restores chrome clears backstack and selects home`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        assertTrue(activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is OnboardingAuthFragment)
        assertEquals(View.GONE, activity.findViewById<BottomNavigationView>(R.id.bottomNav).visibility)

        activity.navigateToHomeAfterOnboarding()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is HomeFragment)
        assertEquals(0, activity.supportFragmentManager.backStackEntryCount)

        val topAppBar = activity.findViewById<MaterialToolbar>(R.id.topAppBar)
        val topDivider = activity.findViewById<View>(R.id.topDivider)
        val bottomDivider = activity.findViewById<View>(R.id.bottomDivider)
        val bottomNav = activity.findViewById<BottomNavigationView>(R.id.bottomNav)

        assertEquals(View.VISIBLE, topAppBar.visibility)
        assertEquals(View.VISIBLE, topDivider.visibility)
        assertEquals(View.VISIBLE, bottomDivider.visibility)
        assertEquals(View.VISIBLE, bottomNav.visibility)
        assertEquals(R.id.nav_home, bottomNav.selectedItemId)
    }

    @Test
    fun `recreation preserves OnboardingAuthFragment hidden chrome and error state`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        val etEmail = activity.findViewById<TextInputEditText>(R.id.etEmail)
        val btnSignIn = activity.findViewById<MaterialButton>(R.id.btnSignIn)
        etEmail.setText("bad-email")
        btnSignIn.performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val errorBefore = activity.findViewById<TextView>(R.id.tvAuthError)
        assertEquals(View.VISIBLE, errorBefore.visibility)

        controller.recreate()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val recreated = controller.get()

        assertTrue(recreated.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is OnboardingAuthFragment)
        assertEquals(View.GONE, recreated.findViewById<BottomNavigationView>(R.id.bottomNav).visibility)
        assertEquals(View.GONE, recreated.findViewById<MaterialToolbar>(R.id.topAppBar).visibility)
        assertEquals(View.GONE, recreated.findViewById<View>(R.id.topDivider).visibility)
        assertEquals(View.GONE, recreated.findViewById<View>(R.id.bottomDivider).visibility)
        assertEquals("bad-email", recreated.findViewById<TextInputEditText>(R.id.etEmail).text?.toString())
        assertEquals(View.VISIBLE, recreated.findViewById<TextView>(R.id.tvAuthError).visibility)
    }

    @Test
    @Config(sdk = [34], qualifiers = "gu")
    fun `language toggle updates LanguagePreferences and AppCompatDelegate application locales`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        activity.findViewById<MaterialButton>(R.id.btnLangEn).performClick()
        awaitCondition {
            runBlocking { languagePreferences.getLanguage() == LanguagePreferences.LANGUAGE_ENGLISH } &&
                AppCompatDelegate.getApplicationLocales().toLanguageTags().startsWith("en")
        }

        assertEquals(
            LanguagePreferences.LANGUAGE_ENGLISH,
            runBlocking { languagePreferences.getLanguage() }
        )
        assertTrue(AppCompatDelegate.getApplicationLocales().toLanguageTags().startsWith("en"))

        val currentActivity = controller.get()
        currentActivity.findViewById<MaterialButton>(R.id.btnLangGu).performClick()
        awaitCondition {
            runBlocking { languagePreferences.getLanguage() == LanguagePreferences.LANGUAGE_GUJARATI } &&
                AppCompatDelegate.getApplicationLocales().toLanguageTags().startsWith("gu")
        }

        assertEquals(
            LanguagePreferences.LANGUAGE_GUJARATI,
            runBlocking { languagePreferences.getLanguage() }
        )
        assertTrue(AppCompatDelegate.getApplicationLocales().toLanguageTags().startsWith("gu"))
    }

    @Test
    fun `root applies system bottom inset when bottomNav is GONE and uses ime inset when VISIBLE`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        assertEquals(View.GONE, activity.findViewById<BottomNavigationView>(R.id.bottomNav).visibility)

        val navBarOnlyInsets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 24, 0, 48))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE)
            .build()
        ViewCompat.dispatchApplyWindowInsets(root, navBarOnlyInsets)
        assertEquals(24, root.paddingTop)
        assertEquals(48, root.paddingBottom)

        val keyboardOpenInsets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 24, 0, 48))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 300))
            .build()
        ViewCompat.dispatchApplyWindowInsets(root, keyboardOpenInsets)
        assertEquals(300, root.paddingBottom)

        activity.navigateToHomeAfterOnboarding()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, activity.findViewById<BottomNavigationView>(R.id.bottomNav).visibility)

        ViewCompat.dispatchApplyWindowInsets(root, navBarOnlyInsets)
        assertEquals(0, root.paddingBottom)
    }

    @Test
    fun `end to end sign in via OnboardingAuthFragment completes onboarding and opens HomeFragment`() {
        val fakeAuthRepository = FakeSignInAuthRepository()
        val workerConfig = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .setTaskExecutor(SynchronousExecutor())
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker? {
                    return if (workerClassName == SyncWorker::class.java.name) {
                        ImmediateSuccessWorker(appContext, workerParameters)
                    } else {
                        null
                    }
                }
            })
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, workerConfig)

        val testSyncManager = SyncManager(
            context = app,
            database = originalContainer.database,
            authRepository = fakeAuthRepository,
            outboxSyncProcessor = null,
            cloudHydrationManager = null,
            supabaseClient = null,
            isNetworkAvailable = { true }
        )

        val testContainer = object : AppContainer by app.container {
            override val authRepository: AuthRepository = fakeAuthRepository
            override val syncManager: SyncManager = testSyncManager
            override val isNetworkAvailable: () -> Boolean = { true }
        }

        setAppContainer(app, testContainer)
        try {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val activity = controller.get()

            assertTrue(activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is OnboardingAuthFragment)

            val etEmail = activity.findViewById<TextInputEditText>(R.id.etEmail)
            val etPassword = activity.findViewById<TextInputEditText>(R.id.etPassword)
            etEmail.setText("farmer@example.com")
            etPassword.setText("secret123")
            etPassword.onCreateInputConnection(EditorInfo())!!
                .performEditorAction(EditorInfo.IME_ACTION_DONE)

            val testDriver = WorkManagerTestInitHelper.getTestDriver(app)
            awaitCondition(timeoutMs = 5_000L) {
                val infos = WorkManager.getInstance(app)
                    .getWorkInfosForUniqueWork(SyncWorker.ONE_TIME_WORK_NAME)
                    .get()
                infos.forEach { info ->
                    if (info.state == androidx.work.WorkInfo.State.ENQUEUED) {
                        testDriver?.setAllConstraintsMet(info.id)
                    }
                }
                activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is HomeFragment
            }

            assertTrue(ownerAuthPreferences.isOnboardingCompleted())
            assertTrue(activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is HomeFragment)
            assertEquals(View.VISIBLE, activity.findViewById<BottomNavigationView>(R.id.bottomNav).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<MaterialToolbar>(R.id.topAppBar).visibility)
            assertEquals(0, activity.supportFragmentManager.backStackEntryCount)
            assertEquals("farmer@example.com", fakeAuthRepository.lastEmail)
        } finally {
            setAppContainer(app, originalContainer)
            WorkManager.getInstance(app).cancelAllWork()
        }
    }

    @Test
    fun `resume does not trigger cloud sync while onboarding is incomplete`() {
        val originalContainer = app.container
        val workerConfig = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .setTaskExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, workerConfig)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val infos = WorkManager.getInstance(app)
            .getWorkInfosForUniqueWork(SyncWorker.ONE_TIME_WORK_NAME)
            .get()
        assertTrue(infos.isEmpty())
        assertTrue(controller.get().supportFragmentManager.findFragmentById(R.id.fragmentContainer) is OnboardingAuthFragment)
    }

    @Test
    @Config(sdk = [34], qualifiers = "w392dp-h851dp")
    fun `invalid credentials via btnSignIn shows high-contrast retry error and stays on OnboardingAuthFragment`() {
        val failingAuthRepository = FakeSignInAuthRepository(
            signInResult = Result.failure(AuthFailure(AuthFailureCode.INVALID_CREDENTIALS))
        )
        val testContainer = object : AppContainer by app.container {
            override val authRepository: AuthRepository = failingAuthRepository
            override val isNetworkAvailable: () -> Boolean = { true }
        }
        setAppContainer(app, testContainer)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        val etEmail = activity.findViewById<TextInputEditText>(R.id.etEmail)
        val etPassword = activity.findViewById<TextInputEditText>(R.id.etPassword)
        val btnSignIn = activity.findViewById<MaterialButton>(R.id.btnSignIn)
        val tvAuthError = activity.findViewById<TextView>(R.id.tvAuthError)

        val minTouchPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            56f,
            activity.resources.displayMetrics
        ).toInt()
        val minBodyTextPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            18f,
            activity.resources.displayMetrics
        )
        assertTrue(btnSignIn.minimumHeight >= minTouchPx)
        assertTrue(etEmail.minimumHeight >= minTouchPx)
        assertTrue(etPassword.minimumHeight >= minTouchPx)
        assertTrue(tvAuthError.textSize >= minBodyTextPx - 0.5f)

        etEmail.setText("farmer@example.com")
        etPassword.setText("wrongpass")
        btnSignIn.performClick()

        awaitCondition {
            tvAuthError.visibility == View.VISIBLE &&
                btnSignIn.text?.toString() == activity.getString(R.string.onboarding_btn_retry)
        }

        assertFalse(ownerAuthPreferences.isOnboardingCompleted())
        assertTrue(activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) is OnboardingAuthFragment)
        assertEquals(activity.getString(R.string.onboarding_error_auth_failed), tvAuthError.text?.toString())
    }

    @Test
    @Config(sdk = [34], qualifiers = "en-w320dp-h480dp")
    fun `compact 320x480 English viewport lays out onboarding controls without overlap clipping or undersized targets`() {
        assertViewportResponsiveLayout(expectedLang = "en", widthDp = 320, heightDp = 480)
    }

    @Test
    @Config(sdk = [34], qualifiers = "gu-w320dp-h480dp")
    fun `compact 320x480 Gujarati viewport lays out onboarding controls without overlap clipping or undersized targets`() {
        assertViewportResponsiveLayout(expectedLang = "gu", widthDp = 320, heightDp = 480)
    }

    @Test
    @Config(sdk = [34], qualifiers = "gu-w392dp-h851dp")
    fun `redmi note 10 392x851 Gujarati viewport lays out onboarding controls cleanly`() {
        assertViewportResponsiveLayout(expectedLang = "gu", widthDp = 392, heightDp = 851)
    }

    @Test
    @Config(sdk = [34], qualifiers = "en-w392dp-h851dp-night")
    fun `night mode preserves deterministic Light theme colors on OnboardingAuthFragment`() {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        try {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val activity = controller.get()
            val fragmentView = activity.supportFragmentManager
                .findFragmentById(R.id.fragmentContainer)!!
                .requireView() as NestedScrollView

            val canvasColor = (fragmentView.background as? ColorDrawable)?.color
            assertEquals(Color.parseColor("#F6F8F3"), canvasColor)

            val card = findFirstView(fragmentView, MaterialCardView::class.java)!!
            assertEquals(Color.parseColor("#FFFFFF"), card.cardBackgroundColor.defaultColor)

            val btnSignIn = fragmentView.findViewById<MaterialButton>(R.id.btnSignIn)
            assertEquals(Color.parseColor("#1B5E20"), btnSignIn.backgroundTintList?.defaultColor)
            assertEquals(Color.parseColor("#FFFFFF"), btnSignIn.currentTextColor)

            val tvAuthError = fragmentView.findViewById<TextView>(R.id.tvAuthError)
            assertEquals(Color.parseColor("#B71C1C"), tvAuthError.currentTextColor)

            assertEquals(
                Color.parseColor("#F6F8F3"),
                ContextCompat.getColor(activity, R.color.onboarding_canvas)
            )
        } finally {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        }
    }

    private fun assertViewportResponsiveLayout(expectedLang: String, widthDp: Int, heightDp: Int) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val activity = controller.get()

        val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val dm = activity.resources.displayMetrics
        val widthPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, widthDp.toFloat(), dm).toInt()
        val heightPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, heightDp.toFloat(), dm).toInt()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, widthPx, heightPx)

        val fragmentView = activity.supportFragmentManager
            .findFragmentById(R.id.fragmentContainer)!!
            .requireView()

        val tvAppName = fragmentView.findViewById<TextView>(R.id.tvAppName)
        val btnLangGu = fragmentView.findViewById<MaterialButton>(R.id.btnLangGu)
        val btnLangEn = fragmentView.findViewById<MaterialButton>(R.id.btnLangEn)
        val languageToggleGroup = fragmentView.findViewById<View>(R.id.languageToggleGroup)
        val etEmail = fragmentView.findViewById<TextInputEditText>(R.id.etEmail)
        val etPassword = fragmentView.findViewById<TextInputEditText>(R.id.etPassword)
        val btnSignIn = fragmentView.findViewById<MaterialButton>(R.id.btnSignIn)
        val tvAuthError = fragmentView.findViewById<TextView>(R.id.tvAuthError)

        // Trigger validation error to verify error state layout at compact height too
        btnSignIn.performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, widthPx, heightPx)
        assertEquals(View.VISIBLE, tvAuthError.visibility)
        assertTrue(tvAuthError.height > 0)

        val minTouchPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 56f, dm).toInt()
        val minBodyTextPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18f, dm)

        assertTrue("tvAppName width must be > 0", tvAppName.width > 0)
        assertTrue("tvAppName must not overlap toggle group", tvAppName.right <= languageToggleGroup.left)
        assertEquals(1, btnLangGu.lineCount.coerceAtLeast(1))
        assertEquals(1, btnLangEn.lineCount.coerceAtLeast(1))
        assertTrue("btnLangGu height ${btnLangGu.height} < $minTouchPx", btnLangGu.height >= minTouchPx)
        assertTrue("btnLangEn height ${btnLangEn.height} < $minTouchPx", btnLangEn.height >= minTouchPx)
        assertTrue("etEmail height ${etEmail.height} < $minTouchPx", etEmail.height >= minTouchPx)
        assertTrue("etPassword height ${etPassword.height} < $minTouchPx", etPassword.height >= minTouchPx)
        assertTrue("btnSignIn height ${btnSignIn.height} < $minTouchPx", btnSignIn.height >= minTouchPx)

        // All visible TextViews must be >= 18sp
        val allTextViews = collectTextViews(fragmentView).filter { it.visibility == View.VISIBLE && it.text.isNotEmpty() }
        assertTrue(allTextViews.isNotEmpty())
        allTextViews.forEach { tv ->
            assertTrue(
                "TextView ${tv.id} ('${tv.text}') textSize ${tv.textSize} < $minBodyTextPx",
                tv.textSize >= minBodyTextPx - 0.5f
            )
        }

        if (expectedLang == "en") {
            assertEquals("KhataVahi", tvAppName.text.toString())
        } else {
            assertEquals("ખાતાવહી", tvAppName.text.toString())
        }
    }

    private fun collectTextViews(root: View): List<TextView> {
        val result = mutableListOf<TextView>()
        if (root is TextView) result.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                result.addAll(collectTextViews(root.getChildAt(i)))
            }
        }
        return result
    }

    private fun <T : View> findFirstView(root: View, clazz: Class<T>): T? {
        if (clazz.isInstance(root)) return clazz.cast(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findFirstView(root.getChildAt(i), clazz)
                if (found != null) return found
            }
        }
        return null
    }

    private fun awaitCondition(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            if (condition()) return
            Thread.sleep(20L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", condition())
    }

    private fun setAppContainer(app: FarmerAccountsApp, container: AppContainer) {
        val field = FarmerAccountsApp::class.java.getDeclaredField("container")
        field.isAccessible = true
        field.set(app, container)
    }

    private fun collectButtons(root: View): List<Button> {
        val result = mutableListOf<Button>()
        if (root is Button) result.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                result.addAll(collectButtons(root.getChildAt(i)))
            }
        }
        return result
    }

    private class FakeSignInAuthRepository(
        private val signInResult: Result<String> = Result.success("owner-1")
    ) : AuthRepository {
        private val _authState = MutableStateFlow<AuthState>(AuthState.Unauthenticated)
        override val authState: StateFlow<AuthState> = _authState.asStateFlow()
        var lastEmail: String? = null

        override suspend fun signIn(email: String, password: String): Result<String> {
            lastEmail = email
            if (signInResult.isSuccess) {
                _authState.value = AuthState.Authenticated("owner-1", email)
            }
            return signInResult
        }

        override suspend fun signUpOwner(email: String, password: String): Result<String> =
            Result.failure(UnsupportedOperationException())

        override suspend fun signOut(): Result<Unit> {
            _authState.value = AuthState.Unauthenticated
            return Result.success(Unit)
        }

        override suspend fun refreshSession(): Result<Unit> = Result.success(Unit)

        override suspend fun getOwnerId(): String? = (_authState.value as? AuthState.Authenticated)?.userId

        override suspend fun isCloudAuthorized(ownerId: String): Boolean = true
    }

    private class ImmediateSuccessWorker(
        appContext: Context,
        params: WorkerParameters
    ) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result = Result.success()
    }
}
