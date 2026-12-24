package org.frknkrc44.hma_oss.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import icu.nullptr.hidemyapplist.common.FilterHolder
import icu.nullptr.hidemyapplist.util.PackageHelper
import org.frknkrc44.hma_oss.databinding.StatItemViewBinding

class StatAdapter() : RecyclerView.Adapter<StatAdapter.ViewHolder>() {

    data class StatItem(
        val packageName: String,
        val filterCount: FilterHolder.FilterCount,
        val refreshing: Boolean,
    ) {
        val totalCount get() = filterCount.totalCount
    }

    private val logs = mutableListOf<StatItem>()

    internal fun addOrUpdateEntry(packageName: String, filterCount: FilterHolder.FilterCount) {
        val position = logs.indexOfFirst { it.packageName == packageName }
        if (position < 0) {
            logs.add(StatItem(packageName, filterCount, PackageHelper.refreshing))
            notifyItemInserted(logs.size - 1)
        } else {
            val item = logs[position]
            if (item.totalCount == filterCount.totalCount && !item.refreshing) return

            logs[position] = StatItem(packageName, filterCount, PackageHelper.refreshing)

            val resort = logs.sortedWith { it1, it2 -> it2.totalCount.compareTo(it1.totalCount) }
            val newIndex = resort.indexOfFirst { it.packageName == packageName }

            logs.clear()
            logs.addAll(resort)

            if (newIndex != position) {
                notifyItemMoved(position, newIndex)
                notifyItemChanged(newIndex)
            } else {
                notifyItemChanged(position)
            }
        }
    }

    internal fun clearEntriesIfNotFound(packageNames: Iterable<String>) {
        val keysToRemove = logs.filter { it.packageName !in packageNames }.map { it.packageName }

        for (key in keysToRemove) {
            val indexOfKey = logs.indexOfFirst { it.packageName == key }
            logs.removeAt(indexOfKey)
            notifyItemRemoved(indexOfKey)
        }
    }

    class ViewHolder(private val binding: StatItemViewBinding) : RecyclerView.ViewHolder(binding.root) {
        private var boundPackage: String? = null

        fun bind(logItem: StatItem) {
            boundPackage = logItem.packageName
            if (logItem.refreshing) {
                binding.icon.setImageDrawable(null)
                binding.tag.text = logItem.packageName
            } else {
                binding.tag.text = PackageHelper.loadAppLabel(logItem.packageName)
                val cachedIcon = PackageHelper.getCachedIcon(logItem.packageName)
                if (cachedIcon != null) {
                    binding.icon.setImageDrawable(cachedIcon)
                } else {
                    binding.icon.setImageDrawable(null)
                    PackageHelper.loadAppIconAsync(logItem.packageName) { drawable ->
                        if (boundPackage == logItem.packageName) {
                            binding.icon.setImageDrawable(drawable)
                        }
                    }
                }
            }

            binding.countPkgMgr.text = logItem.filterCount.packageManagerCount.toString()
            binding.countActLaunch.text = logItem.filterCount.activityLaunchCount.toString()
            binding.countSettings.text = logItem.filterCount.settingsCount.toString()
            binding.countInstallers.text = logItem.filterCount.installerCount.toString()
            binding.countOthers.text = logItem.filterCount.othersCount.toString()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = StatItemViewBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun getItemCount() = logs.size

    override fun getItemId(position: Int) = logs[position].hashCode().toLong()

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(logs[position])
}
