package icu.nullptr.hidemyapplist.ui.view

import android.content.Context
import android.util.AttributeSet
import android.widget.LinearLayout
import androidx.core.view.isVisible
import dev.androidbroadcast.vbpd.CreateMethod
import dev.androidbroadcast.vbpd.viewBinding
import icu.nullptr.hidemyapplist.util.PackageHelper
import org.frknkrc44.hma_oss.databinding.AppItemViewBinding

class AppItemView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    defStyleRes: Int = 0
) : LinearLayout(context, attrs, defStyleAttr, defStyleRes) {

    val binding by viewBinding<AppItemViewBinding>(createMethod = CreateMethod.INFLATE)

    var showEnabled: Boolean
        get() = binding.enabled.isVisible
        set(value) {
            binding.enabled.visibility = if (value) VISIBLE else GONE
        }

    var isChecked: Boolean
        get() = binding.checkbox.isChecked
        set(value) {
            binding.checkbox.isChecked = value
        }

    private var boundPackage: String? = null

    constructor(context: Context, isCheckable: Boolean) : this(context) {
        binding.checkbox.visibility = if (isCheckable) VISIBLE else GONE
    }

    fun load(packageName: String) {
        boundPackage = packageName
        binding.packageName.text = packageName
        try {
            binding.label.text = PackageHelper.loadAppLabel(packageName)
            val cachedIcon = PackageHelper.getCachedIcon(packageName)
            if (cachedIcon != null) {
                binding.icon.setImageDrawable(cachedIcon)
            } else {
                binding.icon.setImageDrawable(null)
                PackageHelper.loadAppIconAsync(packageName) { drawable ->
                    if (boundPackage == packageName) {
                        binding.icon.setImageDrawable(drawable)
                    }
                }
            }
        } catch (_: Throwable) {
            binding.label.text = packageName
            binding.icon.setImageResource(android.R.drawable.sym_def_app_icon)
        }
    }
}
