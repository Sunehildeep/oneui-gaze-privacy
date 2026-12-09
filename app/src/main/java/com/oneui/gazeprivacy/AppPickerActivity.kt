package com.oneui.gazeprivacy

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView

class AppPickerActivity : Activity() {

    private data class AppEntry(
        val packageName: String,
        val label: String,
        val icon: Drawable
    )

    private lateinit var prefs: Prefs
    private lateinit var selected: MutableSet<String>
    private lateinit var countLabel: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var listView: ListView
    private lateinit var adapter: AppAdapter

    private val allApps = mutableListOf<AppEntry>()
    private val filteredApps = mutableListOf<AppEntry>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var queryText = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        selected = prefs.selectedPackages.toMutableSet()

        buildUi()
        loadAppsAsync()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.window_bg))
            setPadding(dp(16), dp(20), dp(16), dp(16))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(12))
        }
        val backBtn = TextView(this).apply {
            text = "‹ Back"
            setTextColor(getColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(8), dp(6), dp(14), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { finish() }
        }
        val titleTv = TextView(this).apply {
            text = "Selected Sensitive Apps"
            setTextColor(getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clearBtn = TextView(this).apply {
            text = "Clear"
            setTextColor(getColor(R.color.accent))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(12), dp(6), dp(8), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                selected.clear()
                prefs.selectedPackages = emptySet()
                updateCount()
                adapter.notifyDataSetChanged()
            }
        }
        topBar.addView(backBtn)
        topBar.addView(titleTv)
        topBar.addView(clearBtn)
        root.addView(topBar)

        val searchBox = EditText(this).apply {
            hint = "Search installed apps..."
            setTextColor(getColor(R.color.text_primary))
            setHintTextColor(getColor(R.color.text_secondary))
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    queryText = s?.toString()?.trim().orEmpty()
                    applyFilter()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        root.addView(
            searchBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        countLabel = TextView(this).apply {
            setTextColor(getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8), 0, dp(8), dp(8))
        }
        updateCount()
        root.addView(countLabel)

        progressBar = ProgressBar(this).apply {
            isIndeterminate = true
            setPadding(0, dp(32), 0, dp(32))
        }
        root.addView(progressBar)

        adapter = AppAdapter()
        listView = ListView(this).apply {
            setBackgroundResource(R.drawable.bg_card)
            dividerHeight = 1
            visibility = View.GONE
            adapter = this@AppPickerActivity.adapter
            setOnItemClickListener { _, _, position, _ ->
                val entry = filteredApps[position]
                if (!selected.add(entry.packageName)) {
                    selected.remove(entry.packageName)
                }
                prefs.selectedPackages = selected
                updateCount()
                this@AppPickerActivity.adapter.notifyDataSetChanged()
            }
        }
        root.addView(
            listView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        setContentView(root)
    }

    private fun loadAppsAsync() {
        Thread {
            val pm = packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            val seen = HashSet<String>()
            val entries = ArrayList<AppEntry>()

            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == packageName || !seen.add(pkg)) continue
                val label = ri.loadLabel(pm)?.toString().takeUnless { it.isNullOrBlank() } ?: pkg
                val icon = ri.loadIcon(pm)
                entries.add(AppEntry(pkg, label, icon))
            }

            entries.sortWith(
                compareByDescending<AppEntry> { selected.contains(it.packageName) }
                    .thenBy { it.label.lowercase() }
            )

            mainHandler.post {
                allApps.clear()
                allApps.addAll(entries)
                progressBar.visibility = View.GONE
                listView.visibility = View.VISIBLE
                applyFilter()
            }
        }.start()
    }

    private fun applyFilter() {
        filteredApps.clear()
        if (queryText.isEmpty()) {
            filteredApps.addAll(allApps)
        } else {
            val q = queryText.lowercase()
            for (item in allApps) {
                if (item.label.lowercase().contains(q) || item.packageName.lowercase().contains(q)) {
                    filteredApps.add(item)
                }
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun updateCount() {
        countLabel.text = when (selected.size) {
            0 -> "No sensitive apps selected yet"
            1 -> "1 app selected"
            else -> "${selected.size} apps selected"
        }
    }

    private inner class AppAdapter : BaseAdapter() {
        override fun getCount(): Int = filteredApps.size
        override fun getItem(position: Int): AppEntry = filteredApps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val entry = filteredApps[position]
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@AppPickerActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))

                val icon = ImageView(this@AppPickerActivity).apply {
                    id = android.R.id.icon
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                        marginEnd = dp(14)
                    }
                }
                val textCol = LinearLayout(this@AppPickerActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(10)
                    }
                }
                val title = TextView(this@AppPickerActivity).apply {
                    id = android.R.id.text1
                    setTextColor(getColor(R.color.text_primary))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                }
                val sub = TextView(this@AppPickerActivity).apply {
                    id = android.R.id.text2
                    setTextColor(getColor(R.color.text_secondary))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                }
                textCol.addView(title)
                textCol.addView(sub)

                val cb = CheckBox(this@AppPickerActivity).apply {
                    id = android.R.id.checkbox
                    isFocusable = false
                    isClickable = false
                }
                addView(icon)
                addView(textCol)
                addView(cb)
            }

            row.findViewById<ImageView>(android.R.id.icon).setImageDrawable(entry.icon)
            row.findViewById<TextView>(android.R.id.text1).text = entry.label
            row.findViewById<TextView>(android.R.id.text2).text = entry.packageName
            row.findViewById<CheckBox>(android.R.id.checkbox).isChecked = selected.contains(entry.packageName)
            return row
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}
