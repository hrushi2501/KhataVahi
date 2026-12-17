package com.farmeraccounts.presentation.onboarding

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.R
import com.farmeraccounts.data.local.preferences.LanguagePreferences
import com.farmeraccounts.databinding.FragmentOnboardingAuthBinding
import com.farmeraccounts.navigation.Navigator
import com.farmeraccounts.presentation.base.ViewModelFactory
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class OnboardingAuthFragment : Fragment() {

    private var _binding: FragmentOnboardingAuthBinding? = null
    private val binding get() = _binding!!

    private val viewModel: OnboardingAuthViewModel by viewModels {
        val app = requireActivity().application as FarmerAccountsApp
        ViewModelFactory(app.container)
    }

    private var isRenderingUiState = false
    private var isUpdatingLanguageToggle = false
    private var lastRenderedPassword: String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentOnboardingAuthBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        lastRenderedPassword = null
        setupLanguageToggle()
        setupActionListeners()
        observeViewModel()
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        setupTextWatchers()
    }

    private fun setupLanguageToggle() {
        val activeLanguage = AppCompatDelegate.getApplicationLocales().get(0)?.language
            ?: resources.configuration.locales[0].language
        val initialCheckedId = if (activeLanguage == LanguagePreferences.LANGUAGE_ENGLISH) {
            R.id.btnLangEn
        } else {
            R.id.btnLangGu
        }

        isUpdatingLanguageToggle = true
        binding.languageToggleGroup.check(initialCheckedId)
        updateLanguageButtonStyles(initialCheckedId)
        isUpdatingLanguageToggle = false

        binding.languageToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isUpdatingLanguageToggle) return@addOnButtonCheckedListener
            updateLanguageButtonStyles(checkedId)
            val tag = if (checkedId == R.id.btnLangEn) {
                LanguagePreferences.LANGUAGE_ENGLISH
            } else {
                LanguagePreferences.LANGUAGE_GUJARATI
            }
            val languagePreferences = (requireActivity().application as FarmerAccountsApp)
                .container
                .languagePreferences
            viewLifecycleOwner.lifecycleScope.launch {
                withContext(NonCancellable) {
                    languagePreferences.setLanguage(tag)
                }
                if (!isAdded) return@launch
                val currentTag = AppCompatDelegate.getApplicationLocales().toLanguageTags()
                if (currentTag != tag) {
                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
                }
            }
        }
    }

    private fun updateLanguageButtonStyles(checkedId: Int) {
        styleLanguageButton(binding.btnLangGu, checked = checkedId == R.id.btnLangGu)
        styleLanguageButton(binding.btnLangEn, checked = checkedId == R.id.btnLangEn)
    }

    private fun styleLanguageButton(button: MaterialButton, checked: Boolean) {
        val context = button.context
        if (checked) {
            button.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(context, R.color.onboarding_primary_container)
            )
            button.setTextColor(
                ContextCompat.getColor(context, R.color.onboarding_on_primary_container)
            )
            button.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(context, R.color.onboarding_primary)
            )
        } else {
            button.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(context, R.color.onboarding_card)
            )
            button.setTextColor(
                ContextCompat.getColor(context, R.color.onboarding_text_primary)
            )
            button.strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(context, R.color.onboarding_outline)
            )
        }
    }

    private fun setupTextWatchers() {
        binding.etEmail.doAfterTextChanged { editable ->
            if (!isRenderingUiState) {
                viewModel.onEmailChanged(editable?.toString().orEmpty())
            }
        }
        binding.etPassword.doAfterTextChanged { editable ->
            if (!isRenderingUiState) {
                viewModel.onPasswordChanged(editable?.toString().orEmpty())
            }
        }
    }

    private fun setupActionListeners() {
        binding.etPassword.setOnEditorActionListener { _, actionId, event ->
            val isDone = actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_ENTER)
            if (isDone) {
                submitCurrentInputs()
                true
            } else {
                false
            }
        }
        binding.btnSignIn.setOnClickListener {
            submitCurrentInputs()
        }
    }

    private fun submitCurrentInputs() {
        hideSoftKeyboard()
        val email = binding.etEmail.text?.toString().orEmpty()
        val password = binding.etPassword.text?.toString().orEmpty()
        viewModel.submitSignIn(email, password)
    }

    private fun hideSoftKeyboard() {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        val token = binding.etPassword.windowToken ?: view?.windowToken
        if (token != null) {
            imm?.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        renderUiState(state)
                    }
                }
                launch {
                    viewModel.navEvents.collect { event ->
                        when (event) {
                            OnboardingNavEvent.NavigateToHome -> {
                                (activity as? Navigator)?.navigateToHomeAfterOnboarding()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderUiState(state: OnboardingAuthUiState) {
        isRenderingUiState = true
        try {
            val currentEmail = binding.etEmail.text?.toString().orEmpty()
            if (currentEmail != state.email) {
                binding.etEmail.setText(state.email)
                binding.etEmail.setSelection(state.email.length)
            }
            val currentPassword = binding.etPassword.text?.toString().orEmpty()
            val shouldSyncPassword = if (lastRenderedPassword == null) {
                state.password.isNotEmpty() && currentPassword != state.password
            } else {
                state.password != lastRenderedPassword && currentPassword != state.password
            }
            if (shouldSyncPassword) {
                binding.etPassword.setText(state.password)
                binding.etPassword.setSelection(state.password.length)
            }
            lastRenderedPassword = state.password
        } finally {
            isRenderingUiState = false
        }

        val enabled = !state.isLoading
        binding.etEmail.isEnabled = enabled
        binding.etPassword.isEnabled = enabled
        binding.tilEmail.isEnabled = enabled
        binding.tilPassword.isEnabled = enabled
        binding.btnSignIn.isEnabled = enabled
        binding.btnLangGu.isEnabled = enabled
        binding.btnLangEn.isEnabled = enabled

        if (state.isLoading) {
            binding.layoutLoading.visibility = View.VISIBLE
            binding.tvLoadingStatus.setText(
                if (state.isRestoringAccounts) {
                    R.string.onboarding_restoring_accounts
                } else {
                    R.string.onboarding_signing_in
                }
            )
        } else {
            binding.layoutLoading.visibility = View.GONE
        }

        val errorType = state.errorType
        if (errorType != null) {
            binding.tvAuthError.visibility = View.VISIBLE
            binding.tvAuthError.setText(errorMessageRes(errorType))
        } else {
            binding.tvAuthError.visibility = View.GONE
            binding.tvAuthError.text = null
        }

        binding.btnSignIn.setText(
            if (state.phase is OnboardingPhase.Error) {
                R.string.onboarding_btn_retry
            } else {
                R.string.onboarding_btn_sign_in_sync
            }
        )
    }

    private fun errorMessageRes(errorType: OnboardingErrorType): Int {
        return when (errorType) {
            OnboardingErrorType.VALIDATION_EMAIL -> R.string.onboarding_error_invalid_email
            OnboardingErrorType.VALIDATION_PASSWORD -> R.string.onboarding_error_password_required
            OnboardingErrorType.VALIDATION_BOTH -> R.string.onboarding_error_invalid_email
            OnboardingErrorType.AUTHENTICATION -> R.string.onboarding_error_auth_failed
            OnboardingErrorType.OFFLINE -> R.string.onboarding_error_offline
            OnboardingErrorType.DATA_FETCH -> R.string.onboarding_error_fetch_failed
            OnboardingErrorType.NOT_CONFIGURED -> R.string.onboarding_error_not_configured
            OnboardingErrorType.OWNER_MISMATCH -> R.string.onboarding_error_owner_mismatch
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        fun newInstance() = OnboardingAuthFragment()
    }
}
