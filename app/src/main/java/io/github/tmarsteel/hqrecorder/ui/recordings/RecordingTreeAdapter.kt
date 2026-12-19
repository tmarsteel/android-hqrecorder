package io.github.tmarsteel.hqrecorder.ui.recordings

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import io.github.tmarsteel.hqrecorder.R
import io.github.tmarsteel.hqrecorder.library.ProjectNode
import io.github.tmarsteel.hqrecorder.library.RecordingNode
import io.github.tmarsteel.hqrecorder.library.SessionNode
import io.github.tmarsteel.hqrecorder.library.TakeNode
import io.github.tmarsteel.hqrecorder.library.TrackNode
import kotlin.time.Duration.Companion.milliseconds

/**
 * Shows the Project -> Session -> Take -> Track hierarchy as an expandable, indented list.
 */
class RecordingTreeAdapter(
    private val context: Context,
    private val listener: Listener,
) : BaseAdapter() {
    private val inflater = LayoutInflater.from(context)
    private val indentPerLevel = context.resources.getDimensionPixelSize(R.dimen.activity_horizontal_margin)

    private var projects: List<ProjectNode> = emptyList()
    private var currentSessionKey: String? = null
    private val expandedKeys = HashSet<String>()
    private var rows: List<Row> = emptyList()

    /**
     * @param expandByDefault keys of the nodes to expand if this is the first time data is shown
     */
    fun setTree(projects: List<ProjectNode>, currentSessionKey: String?, expandByDefault: Collection<String>) {
        if (this.projects.isEmpty()) {
            expandedKeys.addAll(expandByDefault)
        }
        this.projects = projects
        this.currentSessionKey = currentSessionKey
        rebuildRows()
    }

    private fun rebuildRows() {
        val newRows = ArrayList<Row>()
        fun addRecursively(node: RecordingNode, depth: Int) {
            newRows.add(Row(node, depth))
            if (node.key in expandedKeys) {
                node.children.forEach { addRecursively(it, depth + 1) }
            }
        }
        projects.forEach { addRecursively(it, 0) }
        rows = newRows
        notifyDataSetChanged()
    }

    private fun toggleExpanded(node: RecordingNode) {
        if (!expandedKeys.remove(node.key)) {
            expandedKeys.add(node.key)
        }
        rebuildRows()
    }

    override fun getCount() = rows.size
    override fun getItem(position: Int): RecordingNode = rows[position].node
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: inflater.inflate(R.layout.recordings_tree_item, parent, false)
        val (node, depth) = rows[position]
        val isExpandable = node !is TrackNode && node.children.isNotEmpty()
        val isExpanded = node.key in expandedKeys

        view.setPaddingRelative(depth * indentPerLevel, view.paddingTop, view.paddingEnd, view.paddingBottom)
        view.findViewById<TextView>(R.id.recordings_tree_item_title).text = node.name
        view.findViewById<TextView>(R.id.recordings_tree_item_summary).text = summarize(node)

        view.findViewById<ImageView>(R.id.recordings_tree_item_expander).apply {
            visibility = if (isExpandable) View.VISIBLE else View.INVISIBLE
            rotation = if (isExpanded) 90f else 0f
        }

        view.findViewById<ImageButton>(R.id.recordings_tree_item_share_bt).apply {
            val hasContent = node.allTracks.isNotEmpty()
            visibility = if (hasContent) View.VISIBLE else View.INVISIBLE
            contentDescription = context.getString(R.string.recordings_item_share, node.name)
            setOnClickListener { listener.onShare(node) }
        }

        if (isExpandable) {
            view.setOnClickListener { toggleExpanded(node) }
        } else {
            view.setOnClickListener(null)
            view.isClickable = false
        }

        if (node !is TrackNode) {
            view.setOnLongClickListener {
                listener.onLongPress(node, it)
                true
            }
        } else {
            view.setOnLongClickListener(null)
            view.isLongClickable = false
        }

        return view
    }

    private fun summarize(node: RecordingNode): String {
        val resources = context.resources
        val parts = when (node) {
            is ProjectNode -> listOf(
                resources.getQuantityString(R.plurals.recordings_project_summary, node.sessions.size, node.sessions.size),
            )
            is SessionNode -> listOfNotNull(
                resources.getQuantityString(R.plurals.recordings_session_summary, node.takes.size, node.takes.size),
                context.getString(R.string.recordings_current_session_marker).takeIf { node.key == currentSessionKey },
            )
            is TakeNode -> listOfNotNull(
                resources.getQuantityString(R.plurals.recordings_take_summary, node.tracks.size, node.tracks.size),
                formatDuration(node.durationMillis),
                node.recordedAt?.let {
                    DateUtils.formatDateTime(context, it.toEpochMilli(), DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
                },
            )
            is TrackNode -> listOfNotNull(
                node.stored.audio?.let { context.getString(R.string.recordings_metrics, it.sampleRate, it.bitsPerSample) },
                node.stored.audio?.let { formatDuration(it.durationMillis) },
                Formatter.formatShortFileSize(context, node.stored.sizeInBytes),
            )
        }
        return parts.joinToString(context.getString(R.string.recordings_summary_separator))
    }

    private fun formatDuration(millis: Long): String? {
        if (millis <= 0) {
            return null
        }
        return DateUtils.formatElapsedTime(millis.milliseconds.inWholeSeconds)
    }

    private data class Row(val node: RecordingNode, val depth: Int)

    interface Listener {
        fun onShare(node: RecordingNode)
        /** not invoked for tracks */
        fun onLongPress(node: RecordingNode, anchor: View)
    }
}
