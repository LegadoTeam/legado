package io.legado.app.ui.association

import android.app.Dialog
import android.content.DialogInterface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import io.legado.app.R
import io.legado.app.databinding.DialogEditTextBinding
import io.legado.app.help.config.LocalConfig
import io.legado.app.help.storage.BackupArchivePasswordCheck
import io.legado.app.help.storage.BackupPasswordState
import io.legado.app.lib.dialogs.alert
import io.legado.app.utils.FileDoc
import io.legado.app.utils.toastOnUi

/** Confirmation for shared backups, including local settings password verification. */
class ImportDataDialog() : DialogFragment() {
    constructor(type: String, source: String) : this() {
        arguments = Bundle().apply {
            putString("type", type)
            putString("source", source)
        }
    }

    private val viewModel by activityViewModels<FileAssociationViewModel>()
    private val source: String
        get() = requireArguments().getString("source").orEmpty()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val backup = requireArguments().getString("type") == "backup"
        val name = FileDoc.fromUri(Uri.parse(source), false).name
        return AlertDialog.Builder(requireContext())
            .setTitle(if (backup) R.string.restore_confirmation else R.string.import_bookshelf)
            .setMessage(
                if (backup) "$name\n${getString(R.string.backup_file_restore_message)}" else name
            )
            .setPositiveButton(R.string.ok, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
    }

    override fun onStart() {
        super.onStart()
        val alert = requireDialog() as AlertDialog
        alert.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (requireArguments().getString("type") == "backup") {
                inspectBackupAndRestore()
            } else {
                viewModel.importData(requireArguments().getString("type")!!, source)
            }
        }
        viewModel.importingData.observe(this) { importing ->
            isCancelable = !importing
            alert.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = !importing
            alert.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = !importing
            if (importing) alert.setMessage(getString(R.string.importing))
        }
        viewModel.importedData.observe(this) { imported ->
            if (imported) dismissAllowingStateLoss()
        }
    }

    private fun inspectBackupAndRestore() {
        viewModel.execute {
            BackupArchivePasswordCheck.inspect(requireContext(), Uri.parse(source))
        }.onSuccess { state ->
            when (state) {
                BackupPasswordState.NotRequired -> viewModel.importData("backup", source)
                BackupPasswordState.VerifyOnRestore -> showPasswordInput(null)
                is BackupPasswordState.Required -> checkPasswordAndRestore(state)
            }
        }.onError {
            context?.toastOnUi(it.localizedMessage ?: getString(R.string.wrong_format))
        }
    }

    private fun checkPasswordAndRestore(state: BackupPasswordState.Required) {
        val saved = LocalConfig.password
        if (saved.isNullOrBlank()) {
            showPasswordInput(state)
            return
        }
        if (state.verify(saved)) {
            confirmRestore()
        } else {
            showPasswordInput(state, wrong = true)
        }
    }

    private fun showPasswordInput(
        state: BackupPasswordState.Required?,
        wrong: Boolean = false,
    ) {
        val binding = DialogEditTextBinding.inflate(layoutInflater).apply {
            editView.hint = "password"
            editView.inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val dialog = alert(
            titleResource = R.string.set_local_password,
            messageResource = when {
                state == null -> R.string.backup_verify_during_restore
                wrong -> R.string.local_password_wrong
                else -> R.string.local_password_required
            }
        ) {
            customView { binding.root }
            okButton()
            cancelButton()
        }
        // 密码错误时在当前弹窗内提示并清空重输，不再叠加新的对话框
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val input = binding.editView.text?.toString().orEmpty()
            if (input.isNotBlank() && state == null) {
                // The shared-file confirmation was already accepted. Do not claim verification yet.
                dialog.dismiss()
                viewModel.importData("backup", source, input)
            } else if (input.isNotBlank() && state?.verify(input) == true) {
                dialog.dismiss()
                confirmRestore(input)
            } else {
                dialog.setMessage(getString(R.string.local_password_wrong))
                binding.editView.setText("")
                binding.editView.requestFocus()
            }
        }
    }

    private fun confirmRestore(backupPassword: String? = null) {
        alert(
            titleResource = R.string.restore_confirmation,
            messageResource = R.string.restore_backup_confirm
        ) {
            okButton { viewModel.importData("backup", source, backupPassword) }
            cancelButton()
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        if (activity?.isChangingConfigurations != true) activity?.finish()
    }
}
