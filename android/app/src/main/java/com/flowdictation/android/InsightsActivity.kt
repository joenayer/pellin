package com.flowdictation.android

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * SEED-7: Insights — totals counted on this phone from the saved
 * history (see [HistoryInsights]). Opened from History.
 *
 * The states are honest, in this order: history off says so and shows
 * no numbers (entries already saved stay saved, but new dictations are
 * not kept, so a total would understate); an unreadable history says
 * so; an empty history shows the empty line. Numbers appear only when
 * they were counted from entries actually loaded.
 */
class InsightsActivity : FlowActivity() {
    private val adapter = Weeks()
    private var currentWeekStart: java.time.LocalDate? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.activity_insights)
        applyInsets()
        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        findViewById<ListView>(R.id.list_insights_weeks).adapter = adapter
        // D11: the history-off state names a Settings errand; give it
        // the door instead of leaving the trip to memory.
        findViewById<Button>(R.id.insights_open_settings).setOnClickListener {
            startActivity(Intent(this, SettingsPrivacyActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        if (!Prefs(this).historyEnabled) {
            showState(getString(R.string.insights_history_off), showSettingsDoor = true)
            return
        }
        val entries = runCatching { HistoryStore(this).load() }
            .getOrElse {
                showState(getString(R.string.insights_unreadable))
                return
            }
        if (entries.isEmpty()) {
            showState(getString(R.string.insights_empty))
            return
        }
        val summary = HistoryInsights.summarize(
            entries, System.currentTimeMillis(), ZoneId.systemDefault(),
        )
        currentWeekStart = summary.currentWeekStart
        findViewById<TextView>(R.id.insights_state).visibility = View.GONE
        findViewById<View>(R.id.insights_open_settings).visibility = View.GONE
        findViewById<View>(R.id.insights_content).visibility = View.VISIBLE
        findViewById<TextView>(R.id.insights_total_dictations).apply {
            text = summary.dictations.toString()
            // D9: number and label as one screen-reader stop, instead of
            // a bare number followed by a separate label stop.
            contentDescription =
                if (summary.dictations == 1) "1 dictation" else "${summary.dictations} dictations"
        }
        findViewById<TextView>(R.id.insights_total_words).apply {
            text = summary.words.toString()
            contentDescription =
                if (summary.words == 1) "1 word" else "${summary.words} words"
        }
        findViewById<TextView>(R.id.insights_total_time).apply {
            text = HistoryInsights.durationLabel(summary.durationMs)
            contentDescription = "${text} of speaking time"
        }
        adapter.items = summary.weeks
        adapter.notifyDataSetChanged()
    }

    private fun showState(text: String, showSettingsDoor: Boolean = false) {
        findViewById<View>(R.id.insights_content).visibility = View.GONE
        findViewById<TextView>(R.id.insights_state).apply {
            this.text = text
            visibility = View.VISIBLE
        }
        findViewById<View>(R.id.insights_open_settings).visibility =
            if (showSettingsDoor) View.VISIBLE else View.GONE
    }

    private fun weekLabel(week: HistoryInsights.Week): String =
        if (week.weekStart == currentWeekStart) getString(R.string.insights_this_week)
        else getString(
            R.string.insights_week_of,
            week.weekStart.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)),
        )

    private fun weekMeta(week: HistoryInsights.Week): String = buildString {
        append(if (week.dictations == 1) "1 dictation" else "${week.dictations} dictations")
        append(if (week.words == 1) " · 1 word" else " · ${week.words} words")
        append(" · " + HistoryInsights.durationLabel(week.durationMs))
    }

    private inner class Weeks : BaseAdapter() {
        var items: List<HistoryInsights.Week> = emptyList()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].weekStart.toEpochDay()
        override fun getView(position: Int, reused: View?, parent: ViewGroup): View {
            val view = reused ?: layoutInflater.inflate(R.layout.item_insights_week, parent, false)
            val week = items[position]
            view.findViewById<TextView>(R.id.week_label).text = weekLabel(week)
            view.findViewById<TextView>(R.id.week_meta).text = weekMeta(week)
            // D9: the whole row as one screen-reader stop.
            view.contentDescription = "${weekLabel(week)}: ${weekMeta(week)}"
            return view
        }
    }
}
