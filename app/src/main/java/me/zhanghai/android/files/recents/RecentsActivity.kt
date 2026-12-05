package me.zhanghai.android.files.recents

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.tabs.TabLayout
import java.io.File
import java8.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.filelist.FileListActivity

class RecentsActivity : AppActivity() {
    private enum class Tab { RECENT, HISTORY, LARGEST }

    private class Row(val item: Item?, val indent: Int, val more: Int)

    private class RowHolder(
        val root: LinearLayout,
        val icon: ImageView,
        val title: TextView,
        val subtitle: TextView
    ) : RecyclerView.ViewHolder(root)

    private var tab = Tab.RECENT
    private var periodDays = 7
    private var sortBySize = false
    private var typeFilter = RecentsRepository.TYPE_ALL
    private val rootPath = RecentsScanner.rootPath()
    private var currentDir = rootPath
    private val expanded = HashSet<String>()
    private var items: List<Item> = emptyList()
    private var baselineTime = 0L
    private var permissionMissing = false
    private var refreshJob: Job? = null

    private lateinit var toolbar: MaterialToolbar
    private lateinit var filterScroll: HorizontalScrollView
    private lateinit var periodGroup: ChipGroup
    private lateinit var sortGroup: ChipGroup
    private lateinit var typeGroup: ChipGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var emptyView: TextView
    private lateinit var recyclerView: RecyclerView
    private val adapter = RowAdapter()

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            currentDir = currentDir.substringBeforeLast('/')
            if (currentDir.length < rootPath.length) {
                currentDir = rootPath
            }
            expanded.clear()
            onStateChanged()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(buildContent())
        onBackPressedDispatcher.addCallback(this, backCallback)
        updateChrome()
        requestRefresh()
        lifecycleScope.launch { runScan(force = false) }
    }

    override fun onResume() {
        super.onResume()
        if (permissionMissing && RecentsScanner.hasStorageAccess(this)) {
            permissionMissing = false
            lifecycleScope.launch { runScan(force = true) }
        }
    }

    // ---------------------------------------------------------------- UI construction

    private fun buildContent(): View {
        val surface = MaterialColors.getColor(
            this, com.google.android.material.R.attr.colorSurface, 0
        )
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surface)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        toolbar = MaterialToolbar(this).apply {
            navigationIcon = AppCompatResources.getDrawable(
                context, androidx.appcompat.R.drawable.abc_ic_ab_back_material
            )
            setNavigationOnClickListener {
                if (backCallback.isEnabled) {
                    backCallback.handleOnBackPressed()
                } else {
                    finish()
                }
            }
            menu.add(0, MENU_SCAN, 0, R.string.recents_scan_now)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            setOnMenuItemClickListener {
                if (it.itemId == MENU_SCAN) {
                    lifecycleScope.launch { runScan(force = true) }
                    true
                } else {
                    false
                }
            }
        }
        root.addView(toolbar, matchWrap())

        val tabLayout = TabLayout(this).apply {
            tabMode = TabLayout.MODE_FIXED
            addTab(newTab().setText(R.string.recents_tab_recent))
            addTab(newTab().setText(R.string.recents_tab_history))
            addTab(newTab().setText(R.string.recents_tab_largest))
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(selected: TabLayout.Tab) {
                    tab = Tab.values()[selected.position]
                    expanded.clear()
                    onStateChanged()
                }

                override fun onTabUnselected(unselected: TabLayout.Tab) {}

                override fun onTabReselected(reselected: TabLayout.Tab) {}
            })
        }
        root.addView(tabLayout, matchWrap())

        periodGroup = chipGroup(
            listOf(
                R.string.recents_period_24h to 1, R.string.recents_period_7d to 7,
                R.string.recents_period_30d to 30, R.string.recents_period_90d to 90
            ),
            periodDays
        ) {
            periodDays = it
            onStateChanged()
        }
        sortGroup = chipGroup(
            listOf(R.string.recents_sort_date to 0, R.string.recents_sort_size to 1),
            if (sortBySize) 1 else 0
        ) {
            sortBySize = it == 1
            onStateChanged()
        }
        typeGroup = chipGroup(
            listOf(
                R.string.recents_filter_all to RecentsRepository.TYPE_ALL,
                R.string.recents_type_new to RecentsScanner.TYPE_NEW,
                R.string.recents_type_modified to RecentsScanner.TYPE_MODIFIED,
                R.string.recents_type_deleted to RecentsScanner.TYPE_DELETED
            ),
            typeFilter
        ) {
            typeFilter = it
            onStateChanged()
        }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            addView(periodGroup)
            addView(spacer(), LinearLayout.LayoutParams(dp(16), dp(1)))
            addView(sortGroup)
            addView(spacer(), LinearLayout.LayoutParams(dp(16), dp(1)))
            addView(typeGroup)
        }
        filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            // HorizontalScrollView's default child height is MATCH_PARENT, which would stretch the
            // chip row over the whole screen.
            addView(
                filterRow,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        root.addView(filterScroll, matchWrap())

        progress = LinearProgressIndicator(this).apply {
            isIndeterminate = true
            visibility = View.INVISIBLE
        }
        root.addView(progress, matchWrap())

        val content = FrameLayout(this)
        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@RecentsActivity)
            adapter = this@RecentsActivity.adapter
            clipToPadding = false
            setPadding(0, 0, 0, dp(16))
        }
        content.addView(
            recyclerView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        emptyView = TextView(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            visibility = View.GONE
            setTextColor(ColorUtils.setAlphaComponent(
                MaterialColors.getColor(
                    this, com.google.android.material.R.attr.colorOnSurface, 0
                ), 180
            ))
        }
        content.addView(
            emptyView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        root.addView(content, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        return root
    }

    private fun chipGroup(
        options: List<Pair<Int, Int>>,
        selected: Int,
        onSelected: (Int) -> Unit
    ): ChipGroup =
        ChipGroup(this).apply {
            isSingleLine = true
            isSingleSelection = true
            isSelectionRequired = true
            for ((labelRes, value) in options) {
                val chip = Chip(context).apply {
                    id = View.generateViewId()
                    setText(labelRes)
                    isCheckable = true
                    isChecked = value == selected
                }
                addView(chip)
                chip.setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) {
                        onSelected(value)
                    }
                }
            }
        }

    // A bare View with wrap_content takes all the space it is offered, so it needs a fixed size.
    private fun spacer(): View = View(this)

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---------------------------------------------------------------- state and loading

    private fun onStateChanged() {
        updateChrome()
        requestRefresh()
    }

    private fun updateChrome() {
        toolbar.title =
            if (tab == Tab.LARGEST && currentDir != rootPath) {
                currentDir.substringAfterLast('/')
            } else {
                getString(R.string.recents_title)
            }
        filterScroll.visibility = if (tab == Tab.LARGEST) View.GONE else View.VISIBLE
        typeGroup.visibility = if (tab == Tab.HISTORY) View.VISIBLE else View.GONE
        backCallback.isEnabled = tab == Tab.LARGEST && currentDir != rootPath
    }

    private fun requestRefresh() {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            val context = applicationContext
            val currentTab = tab
            val since = System.currentTimeMillis() - periodDays * DateUtils.DAY_IN_MILLIS
            val type = typeFilter
            val dir = currentDir
            val loaded = withContext(Dispatchers.IO) {
                baselineTime = RecentsRepository.baselineTime(context)
                when (currentTab) {
                    Tab.RECENT -> RecentsRepository.loadRecent(context, since)
                    Tab.HISTORY -> RecentsRepository.loadHistory(context, since, type)
                    Tab.LARGEST -> RecentsRepository.loadDirectory(context, dir)
                }
            }
            items = loaded
            rebuildRows()
        }
    }

    private fun rebuildRows() {
        val sorted = when {
            tab == Tab.LARGEST -> items
            sortBySize -> items.sortedByDescending { it.size }
            else -> items.sortedByDescending { it.time }
        }
        val rows = ArrayList<Row>()
        for (item in sorted) {
            rows.add(Row(item, 0, 0))
            if (item.isDir && item.children.isNotEmpty() && item.key in expanded) {
                val children = item.children.sortedByDescending { it.size }
                for (entry in children.take(MAX_CHILD_ROWS)) {
                    rows.add(
                        Row(
                            Item(entry.path, false, 1, entry.size, entry.time, entry.type), 1, 0
                        )
                    )
                }
                if (children.size > MAX_CHILD_ROWS) {
                    rows.add(Row(null, 1, children.size - MAX_CHILD_ROWS))
                }
            }
        }
        adapter.submit(rows)
        updateEmptyView(rows.isEmpty())
    }

    private fun updateEmptyView(isEmpty: Boolean) {
        emptyView.setOnClickListener(null)
        emptyView.isClickable = false
        when {
            permissionMissing -> {
                emptyView.setText(R.string.recents_no_permission)
                emptyView.visibility = View.VISIBLE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    emptyView.setOnClickListener { openAllFilesAccessSettings() }
                }
            }
            !isEmpty -> emptyView.visibility = View.GONE
            baselineTime == 0L -> {
                emptyView.setText(R.string.recents_scanning)
                emptyView.visibility = View.VISIBLE
            }
            tab == Tab.HISTORY -> {
                emptyView.text = getString(
                    R.string.recents_history_empty,
                    DateFormat.getMediumDateFormat(this).format(baselineTime) + " " +
                        DateFormat.getTimeFormat(this).format(baselineTime)
                )
                emptyView.visibility = View.VISIBLE
            }
            else -> {
                emptyView.setText(R.string.recents_empty)
                emptyView.visibility = View.VISIBLE
            }
        }
    }

    private fun openAllFilesAccessSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.recents_no_permission, Toast.LENGTH_LONG).show()
        }
    }

    private suspend fun runScan(force: Boolean) {
        if (!RecentsScanner.hasStorageAccess(this)) {
            permissionMissing = true
            updateEmptyView(items.isEmpty())
            return
        }
        permissionMissing = false
        progress.visibility = View.VISIBLE
        try {
            RecentsScanner.scan(applicationContext, force)
        } finally {
            progress.visibility = View.INVISIBLE
        }
        requestRefresh()
    }

    // ---------------------------------------------------------------- actions

    private fun onRowClick(row: Row) {
        val item = row.item ?: return
        if (tab == Tab.LARGEST) {
            if (item.isDir) {
                currentDir = item.path
                expanded.clear()
                onStateChanged()
            } else {
                showActions(item)
            }
            return
        }
        if (item.isDir && item.children.isNotEmpty()) {
            if (!expanded.add(item.key)) {
                expanded.remove(item.key)
            }
            rebuildRows()
        } else {
            showActions(item)
        }
    }

    private fun showActions(item: Item) {
        val folder = if (item.isDir) item.path else item.path.substringBeforeLast('/')
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        if (File(folder).isDirectory) {
            labels.add(getString(R.string.recents_open_folder))
            actions.add { openFolder(folder) }
        }
        if (item.type != RecentsScanner.TYPE_DELETED) {
            labels.add(getString(R.string.recents_delete))
            actions.add { confirmDelete(item) }
        }
        if (labels.isEmpty()) {
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(displayName(item))
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .show()
    }

    private fun openFolder(folder: String) {
        startActivity(FileListActivity.createViewIntent(Paths.get(folder)))
    }

    private fun confirmDelete(item: Item) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.recents_delete_confirm_title)
            .setMessage(
                getString(R.string.recents_delete_confirm_message, displayName(item), summary(item))
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.recents_delete) { _, _ -> delete(item) }
            .show()
    }

    private fun delete(item: Item) {
        lifecycleScope.launch {
            progress.visibility = View.VISIBLE
            val ok = when {
                item.wholeDir -> RecentsScanner.deleteDirectory(item.path)
                item.isDir -> RecentsScanner.deleteFiles(item.children.map { it.path })
                else -> RecentsScanner.deleteFiles(listOf(item.path))
            }
            if (!ok) {
                Toast.makeText(
                    this@RecentsActivity, R.string.recents_delete_failed, Toast.LENGTH_LONG
                ).show()
            }
            // Rescanning also records this deletion in the history.
            runScan(force = true)
        }
    }

    // ---------------------------------------------------------------- formatting

    private fun relativePath(path: String): String {
        val relative = path.removePrefix(rootPath).trimStart('/')
        return if (relative.isEmpty()) getString(R.string.recents_storage_root) else relative
    }

    private fun displayName(item: Item): String =
        when {
            !item.isDir -> item.path.substringAfterLast('/')
            tab == Tab.LARGEST -> item.path.substringAfterLast('/')
            else -> relativePath(item.path)
        }

    private fun summary(item: Item): String {
        val parts = ArrayList<String>()
        if (item.isDir) {
            parts.add(resources.getQuantityString(R.plurals.recents_files_count, item.count,
                item.count))
        }
        parts.add(Formatter.formatFileSize(this, item.size))
        return parts.joinToString(" · ")
    }

    private fun subtitle(item: Item, indent: Int): String {
        val parts = ArrayList<String>()
        when (item.type) {
            RecentsScanner.TYPE_NEW -> parts.add(getString(R.string.recents_type_new))
            RecentsScanner.TYPE_MODIFIED -> parts.add(getString(R.string.recents_type_modified))
            RecentsScanner.TYPE_DELETED -> parts.add(getString(R.string.recents_type_deleted))
        }
        parts.add(summary(item))
        if (item.time > 0) {
            parts.add(
                DateUtils.getRelativeTimeSpanString(
                    item.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS,
                    DateUtils.FORMAT_ABBREV_RELATIVE
                ).toString()
            )
        }
        if (!item.isDir && indent == 0 && tab != Tab.LARGEST) {
            parts.add(relativePath(item.path.substringBeforeLast('/')))
        }
        return parts.joinToString(" · ")
    }

    // ---------------------------------------------------------------- adapter

    private inner class RowAdapter : RecyclerView.Adapter<RowHolder>() {
        private var rows: List<Row> = emptyList()

        fun submit(newRows: List<Row>) {
            rows = newRows
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
            val context = this@RecentsActivity
            val onSurface = MaterialColors.getColor(
                parent, com.google.android.material.R.attr.colorOnSurface, 0
            )
            val icon = ImageView(context).apply {
                ImageViewCompat.setImageTintList(
                    this, android.content.res.ColorStateList.valueOf(onSurface)
                )
            }
            val title = TextView(context).apply {
                TextViewCompat.setTextAppearance(
                    this, com.google.android.material.R.style.TextAppearance_MaterialComponents_Subtitle1
                )
                setTextColor(onSurface)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            val subtitle = TextView(context).apply {
                TextViewCompat.setTextAppearance(
                    this, com.google.android.material.R.style.TextAppearance_MaterialComponents_Body2
                )
                setTextColor(ColorUtils.setAlphaComponent(onSurface, 170))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(title)
                addView(subtitle)
            }
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                val attrs = context.obtainStyledAttributes(
                    intArrayOf(android.R.attr.selectableItemBackground)
                )
                background = attrs.getDrawable(0)
                attrs.recycle()
                addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))
                addView(
                    texts,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(16)
                    }
                )
            }
            return RowHolder(root, icon, title, subtitle)
        }

        override fun onBindViewHolder(holder: RowHolder, position: Int) {
            val row = rows[position]
            val item = row.item
            holder.root.setPadding(dp(16 + 28 * row.indent), dp(8), dp(16), dp(8))
            if (item == null) {
                holder.icon.visibility = View.INVISIBLE
                holder.title.text = getString(R.string.recents_more, row.more)
                holder.title.paintFlags = holder.title.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                holder.subtitle.visibility = View.GONE
                holder.root.setOnClickListener(null)
                holder.root.setOnLongClickListener(null)
                holder.root.isClickable = false
                holder.root.isLongClickable = false
                return
            }
            holder.icon.visibility = View.VISIBLE
            holder.icon.setImageResource(
                if (item.isDir) R.drawable.directory_icon_white_24dp
                else R.drawable.file_icon_white_24dp
            )
            val deleted = item.type == RecentsScanner.TYPE_DELETED
            holder.title.text = displayName(item)
            holder.title.paintFlags = if (deleted) {
                holder.title.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
            } else {
                holder.title.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
            }
            holder.subtitle.visibility = View.VISIBLE
            holder.subtitle.text = subtitle(item, row.indent)
            holder.root.setOnClickListener { onRowClick(row) }
            holder.root.setOnLongClickListener {
                showActions(item)
                true
            }
        }
    }

    companion object {
        private const val MENU_SCAN = 1
        private const val MAX_CHILD_ROWS = 200
    }
}
