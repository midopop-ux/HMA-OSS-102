package org.frknkrc44.hma_oss.ui.fragment

import android.os.Bundle
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.navArgs
import icu.nullptr.hidemyapplist.service.PrefManager
import icu.nullptr.hidemyapplist.ui.fragment.AppSelectFragment
import icu.nullptr.hidemyapplist.util.PackageHelper
import icu.nullptr.hidemyapplist.util.PackageHelper.Comparators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.frknkrc44.hma_oss.ui.adapter.AppPresetAdapter

class AppPresetFragment() : AppSelectFragment() {

    override val firstComparator: Comparator<String> = Comparator.comparing(PackageHelper::exists).reversed()

    private val args by lazy { navArgs<AppPresetFragmentArgs>() }
    private var presetSortJob: Job? = null

    override val adapter by lazy { AppPresetAdapter(args.value.name) }

    override fun getFragmentTitle() = args.value.title

    override fun sortList() {
        if (view == null) return
        presetSortJob?.cancel()
        presetSortJob = viewLifecycleOwner.lifecycleScope.launch {
            sortPresetList()
            applyFilter()
        }
    }

    suspend fun sortPresetList() {
        val snapshot = adapter.packages.toList()
        val sorted = withContext(Dispatchers.Default) {
            var comparator = when (PrefManager.appFilter_sortMethod) {
                PrefManager.SortMethod.BY_LABEL -> Comparators.byLabel
                PrefManager.SortMethod.BY_PACKAGE_NAME -> Comparators.byPackageName
                PrefManager.SortMethod.BY_INSTALL_TIME -> Comparators.byInstallTime
                PrefManager.SortMethod.BY_UPDATE_TIME -> Comparators.byUpdateTime
            }
            if (PrefManager.appFilter_reverseOrder) comparator = comparator.reversed()
            snapshot.sortedWith(firstComparator.then(comparator))
        }

        adapter.packages.clear()
        adapter.packages += sorted
    }

    override fun invalidateCache() {
        super.invalidateCache()
        adapter.updateList()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        viewLifecycleOwner.lifecycleScope.launch {
            binding.swipeRefresh.isRefreshing = true
            adapter.updateList()
            sortPresetList()
            applyFilter()
            binding.swipeRefresh.isRefreshing = PackageHelper.refreshing
        }
    }
}
