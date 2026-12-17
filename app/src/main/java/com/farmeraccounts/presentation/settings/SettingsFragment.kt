package com.farmeraccounts.presentation.settings

import android.os.Bundle
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.farmeraccounts.FarmerAccountsApp
import com.farmeraccounts.R
import com.farmeraccounts.core.theme.ThemeMode
import com.farmeraccounts.data.sync.SyncStatus
import com.farmeraccounts.databinding.DialogOwnerAuthBinding
import com.farmeraccounts.databinding.FragmentSettingsBinding
import com.farmeraccounts.domain.repository.AuthState
import com.farmeraccounts.navigation.Navigator
import com.farmeraccounts.presentation.base.ViewModelFactory
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: SettingsViewModel by viewModels {
        val app = requireActivity().application as FarmerAccountsApp
        ViewModelFactory(app.container)
    }

    private var backupBusy = false
    private var isUpdatingThemeSwitch = false
    private var activeDialog: AlertDialog? = null
    private val createBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) showBackupPassword(uri, restore = false)
    }
    private val openBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) showBackupPassword(uri, restore = true)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        (activity as? Navigator)?.setToolbarTitle(getString(R.string.title_settings))

        binding.tvSyncStatus.setOnClickListener {
            val status = viewModel.syncStatus.value
            if (status is SyncStatus.Error && status.message == com.farmeraccounts.data.sync.SyncManager.ADOPTION_REVIEW_REQUIRED) {
                showAdoptionPreview()
            } else if (status is SyncStatus.Error && status.requiresAttention) {
                ConflictReviewDialog.show(this)
            }
        }
        setupListeners()
        setupLanguageSelector()
        observeUiState()
    }

    private fun showAdoptionPreview() {
        val app = requireActivity().application as FarmerAccountsApp
        val sync = app.container.syncManager
        Toast.makeText(requireContext(), R.string.adoption_loading, Toast.LENGTH_SHORT).show()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val preview = sync.adoptionPreview()
                if (!isAdded || _binding == null) return@launch
                val account = when (val state = viewModel.authState.value) {
                    is AuthState.Authenticated -> state.email
                    is AuthState.Offline -> state.email
                    else -> preview.ownerId
                }
                showTrackedDialog(
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.adoption_title)
                        .setMessage(getString(R.string.adoption_preview,account,preview.localRecords,
                            getString(if (preview.cloudHasRecords) R.string.adoption_yes else R.string.adoption_no),preview.collisionCount))
                        .setPositiveButton(R.string.adoption_approve) { _, _ ->
                            viewLifecycleOwner.lifecycleScope.launch {
                                try { sync.approveAdoption(preview) }
                                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                catch (_: Exception) { if (isAdded) Toast.makeText(requireContext(),R.string.adoption_error,Toast.LENGTH_LONG).show() }
                            }
                        }
                        .setNegativeButton(R.string.btn_cancel,null)
                        .create()
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { if (isAdded) Toast.makeText(requireContext(),R.string.adoption_error,Toast.LENGTH_LONG).show() }
        }
    }

    private fun setupListeners() {
        binding.btnExportBackup.setOnClickListener {
            if (!backupBusy) createBackup.launch("KhataVahi-${java.time.LocalDate.now()}.kvbackup")
        }
        binding.btnRestoreBackup.setOnClickListener {
            if (!backupBusy) showTrackedDialog(
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.restore_backup).setMessage(R.string.restore_empty_warning)
                    .setPositiveButton(R.string.restore_backup) { _, _ -> openBackup.launch(arrayOf("application/octet-stream", "application/zip")) }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .create()
            )
        }
        binding.btnExpenseHistory.setOnClickListener { (activity as? Navigator)?.navigateToHistory(false) }
        binding.btnDeletedHistory.setOnClickListener { (activity as? Navigator)?.navigateToHistory(true) }
        // Toggle switch directly (works with touch, keyboard, and TalkBack)
        binding.switchDarkMode.setOnCheckedChangeListener { _, isChecked ->
            if (!isUpdatingThemeSwitch) {
                viewModel.toggleDarkMode(isChecked)
            }
        }

        // Tapping anywhere on the theme card also toggles the switch
        binding.cardThemeToggle.setOnClickListener {
            binding.switchDarkMode.toggle()
        }

        binding.btnOwnerAuth.setOnClickListener {
            val currentAuth = viewModel.authState.value
            if (currentAuth is AuthState.Authenticated || currentAuth is AuthState.Offline) {
                showTrackedDialog(
                    AlertDialog.Builder(requireContext())
                        .setTitle(R.string.btn_owner_logout)
                        .setMessage(getString(R.string.logout_confirmation))
                        .setPositiveButton(R.string.btn_owner_logout) { _, _ ->
                            viewModel.signOut()
                        }
                        .setNegativeButton(R.string.btn_cancel, null)
                        .create()
                )
            } else {
                showOwnerAuthDialog()
            }
        }

        binding.btnBack.setOnClickListener {
            val nav = activity as? Navigator
            if (nav?.navigateBack() != true) {
                nav?.navigateToHome()
            }
        }
    }

    private fun showBackupPassword(uri: Uri, restore: Boolean) {
        if (!isAdded || backupBusy) return
        val form = com.farmeraccounts.databinding.DialogBackupPasswordBinding.inflate(layoutInflater)
        form.tilPasswordConfirm.visibility = if (restore) View.GONE else View.VISIBLE
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (restore) R.string.restore_backup else R.string.export_backup)
            .setMessage(R.string.backup_password_help).setView(form.root)
            .setPositiveButton(if (restore) R.string.restore_backup else R.string.export_backup, null)
            .setNegativeButton(R.string.btn_cancel, null).create()
        dialog.setOnDismissListener {
            form.etBackupPassword.text?.clear(); form.etPasswordConfirm.text?.clear()
            if (activeDialog === dialog) activeDialog = null
        }
        dialog.setOnShowListener {
            dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val password = form.etBackupPassword.text?.toString().orEmpty()
                val count = password.codePointCount(0, password.length)
                if (count !in 12..128 || (!restore && password != form.etPasswordConfirm.text?.toString())) {
                    form.tilBackupPassword.error = getString(R.string.backup_password_invalid)
                    return@setOnClickListener
                }
                val chars = password.toCharArray()
                dialog.dismiss()
                backupBusy = true
                binding.btnExportBackup.isEnabled = false; binding.btnRestoreBackup.isEnabled = false
                binding.tvBackupResult.visibility = View.VISIBLE
                binding.tvBackupResult.setText(R.string.backup_working)
                val appContext = requireContext().applicationContext
                val db = (requireActivity().application as FarmerAccountsApp).container.database
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val service = com.farmeraccounts.data.backup.LedgerBackupRepository(appContext, db)
                        val result = if (restore) service.restore(uri, chars) else service.export(uri, chars)
                        val resultMessage = getString(if (restore) R.string.backup_restore_success else R.string.backup_export_success) +
                            if (!restore && result.hasUnsavedDrafts) "\n" + getString(R.string.backup_drafts_excluded) else ""
                        _binding?.tvBackupResult?.text = resultMessage
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { _binding?.tvBackupResult?.setText(R.string.backup_operation_failed) }
                    finally {
                        chars.fill('\u0000'); backupBusy = false
                        _binding?.btnExportBackup?.isEnabled = true; _binding?.btnRestoreBackup?.isEnabled = true
                    }
                }
            }
        }
        showTrackedDialog(dialog, clearPreviousDismiss = false)
    }

    private fun setupLanguageSelector() {
        val language = AppCompatDelegate.getApplicationLocales().get(0)?.language ?: resources.configuration.locales[0].language
        binding.languageOptions.check(
            if (language == "en") R.id.languageEnglish else R.id.languageGujarati
        )
        binding.languageOptions.setOnCheckedChangeListener { _, checkedId ->
            val languageTag = if (checkedId == R.id.languageEnglish) "en" else "gu"
            val currentTag = AppCompatDelegate.getApplicationLocales().toLanguageTags()
            if (currentTag != languageTag) {
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(languageTag))
            }
        }
    }

    private fun showOwnerAuthDialog() {
        val dialogBinding = DialogOwnerAuthBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(requireContext())
            .setView(dialogBinding.root)
            .create()

        dialogBinding.btnCancelAuth.setOnClickListener {
            dialog.dismiss()
        }

        dialogBinding.btnSubmitAuth.setOnClickListener {
            val email = dialogBinding.etEmail.text?.toString()?.trim().orEmpty()
            val password = dialogBinding.etPassword.text?.toString().orEmpty()

            if (email.isBlank() || password.isEmpty()) {
                dialogBinding.tvAuthError.visibility = View.VISIBLE
                dialogBinding.tvAuthError.text = getString(R.string.auth_fields_required)
                return@setOnClickListener
            }

            dialogBinding.progressAuth.visibility = View.VISIBLE
            dialogBinding.btnSubmitAuth.isEnabled = false
            dialogBinding.tvAuthError.visibility = View.GONE

            viewModel.signIn(email, password) { result ->
                if (!isAdded || _binding == null) return@signIn
                dialogBinding.progressAuth.visibility = View.GONE
                dialogBinding.btnSubmitAuth.isEnabled = true
                if (result.isSuccess) {
                    Toast.makeText(requireContext(), getString(R.string.auth_success), Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                } else {
                    dialogBinding.tvAuthError.visibility = View.VISIBLE
                    dialogBinding.tvAuthError.text = getString(R.string.auth_failed)
                }
            }
        }

        showTrackedDialog(dialog)
    }

    private fun showTrackedDialog(dialog: AlertDialog, clearPreviousDismiss: Boolean = true) {
        activeDialog?.dismiss()
        activeDialog = dialog
        if (clearPreviousDismiss) {
            dialog.setOnDismissListener {
                if (activeDialog === dialog) activeDialog = null
            }
        }
        dialog.show()
    }

    private fun observeUiState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        if (binding.switchDarkMode.isChecked != state.isDarkMode) {
                            isUpdatingThemeSwitch = true
                            binding.switchDarkMode.isChecked = state.isDarkMode
                            isUpdatingThemeSwitch = false
                        }

                        binding.tvThemeStatus.text = if (state.themeMode == ThemeMode.DARK) {
                            getString(R.string.theme_dark_status)
                        } else {
                            getString(R.string.theme_light_status)
                        }
                    }
                }

                launch {
                    viewModel.authState.collect { auth ->
                        when (auth) {
                            is AuthState.Authenticated -> {
                                binding.tvAccountStatus.text = getString(R.string.account_owner_format, auth.email)
                                binding.btnOwnerAuth.text = getString(R.string.btn_owner_logout)
                            }
                            is AuthState.Offline -> {
                                binding.tvAccountStatus.text = getString(R.string.account_offline_owner_format, auth.email)
                                binding.btnOwnerAuth.text = getString(R.string.btn_owner_logout)
                            }
                            is AuthState.Unauthenticated, is AuthState.Error -> {
                                binding.tvAccountStatus.text = getString(R.string.account_not_logged_in)
                                binding.btnOwnerAuth.text = getString(R.string.btn_owner_login)
                            }
                        }
                    }
                }

                launch {
                    combine(viewModel.authState, viewModel.syncStatus) { auth, sync ->
                        when {
                            auth is AuthState.Unauthenticated || auth is AuthState.Error ->
                                R.string.backup_login_needed
                            sync is SyncStatus.Error && sync.requiresAttention -> R.string.backup_attention
                            sync is SyncStatus.Syncing -> R.string.backup_pending
                            sync is SyncStatus.Idle && sync.pendingCount > 0 -> R.string.backup_pending
                            sync is SyncStatus.Offline && sync.pendingCount > 0 -> R.string.backup_pending
                            sync is SyncStatus.Error && sync.pendingCount > 0 -> R.string.backup_pending
                            sync is SyncStatus.Idle && sync.lastSyncTimestamp > 0 &&
                                auth is AuthState.Authenticated -> R.string.backup_saved_online
                            else -> R.string.backup_saved_phone
                        }
                    }.collect { statusText ->
                        binding.tvSyncStatus.setText(statusText)
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroyView()
        _binding = null
    }

    companion object {
        fun newInstance() = SettingsFragment()
    }
}

