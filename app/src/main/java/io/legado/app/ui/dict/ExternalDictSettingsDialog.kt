package io.legado.app.ui.dict

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.constant.PreferKey
import io.legado.app.databinding.DialogExternalDictSettingsBinding
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefString
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.putPrefString
import io.legado.app.utils.viewbindingdelegate.viewBinding

/**
 * 应用词典设置弹窗：在一处集中配置「直接打开默认辞典」与「默认外部辞典」。
 * 阅读页选词后调用外部辞典时，按这里的配置决定直接启动默认应用还是弹出应用列表。
 */
class ExternalDictSettingsDialog : BaseDialogFragment(R.layout.dialog_external_dict_settings) {

    private val binding by viewBinding(DialogExternalDictSettingsBinding::bind)

    private val apps by lazy {
        ColorDictProtocol.queryApps(requireContext(), loadIcons = false)
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        binding.cbDirectLaunch.isChecked =
            requireContext().getPrefBoolean(PreferKey.externalDictDirectLaunch, false)
        upDefaultAppSummary()
        initView()
    }

    private fun initView() {
        binding.llDirectLaunch.setOnClickListener {
            binding.cbDirectLaunch.toggle()
        }
        binding.cbDirectLaunch.setOnCheckedChangeListener { _, isChecked ->
            requireContext().putPrefBoolean(PreferKey.externalDictDirectLaunch, isChecked)
        }
        binding.llDefaultApp.setOnClickListener {
            showAppChooser()
        }
    }

    private fun upDefaultAppSummary() {
        val key = requireContext().getPrefString(PreferKey.externalDictApp).orEmpty()
        binding.tvDefaultAppSummary.text = if (key.isEmpty()) {
            getString(R.string.external_dict_auto_default)
        } else {
            apps.firstOrNull { it.componentKey == key }?.label
                ?: getString(R.string.external_dict_auto_default)
        }
    }

    private fun showAppChooser() {
        val labels = ArrayList<String>()
        val keys = ArrayList<String>()
        labels.add(getString(R.string.external_dict_auto_default))
        keys.add("")
        apps.forEach {
            labels.add(it.label)
            keys.add(it.componentKey)
        }
        val current = requireContext().getPrefString(PreferKey.externalDictApp).orEmpty()
        val checked = keys.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.external_dict_default_app)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                requireContext().putPrefString(PreferKey.externalDictApp, keys[which])
                upDefaultAppSummary()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

}
