package io.github.tmarsteel.hqrecorder.ui.settings

import android.content.Context
import android.database.DataSetObserver
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.core.view.allViews
import io.github.tmarsteel.hqrecorder.R
import io.github.tmarsteel.hqrecorder.recording.Channel
import io.github.tmarsteel.hqrecorder.recording.ChannelMask
import io.github.tmarsteel.hqrecorder.recording.RecordingConfig
import io.github.tmarsteel.hqrecorder.util.setSelectedItemByPredicate

class TrackConfigAdapter(context: Context) : BaseAdapter() {
    var channelMask: ChannelMask = ChannelMask.EMPTY
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    private val layoutInflater = LayoutInflater.from(context)
    private val _trackConfigs = ArrayList<RecordingConfig.InputTrackConfig>()
    val trackConfigs: List<RecordingConfig.InputTrackConfig>
        get() = _trackConfigs

    /**
     * Keeps one child per track in [container]. Unlike a [android.widget.ListView], that works within a scrolling parent.
     */
    fun showIn(container: LinearLayout) {
        // the views of all tracks have the same IDs, so restoring their state would give all tracks the same label
        container.isSaveFromParentEnabled = false

        fun updateViews() {
            if (container.childCount > count) {
                // otherwise the focus moves to the first track, which scrolls there
                container.clearFocus()
                container.removeViews(count, container.childCount - count)
            }
            for (position in 0 until count) {
                val existingView = container.getChildAt(position)
                val view = getView(position, existingView, container)
                if (existingView == null) {
                    container.addView(view)
                }
            }
        }

        registerDataSetObserver(object : DataSetObserver() {
            override fun onChanged() {
                updateViews()
            }
        })
        updateViews()
    }

    private fun createView(parent: ViewGroup): View {
        return layoutInflater.inflate(R.layout.view_settings_track_config, parent, false)
    }

    override fun getItem(position: Int): RecordingConfig.InputTrackConfig {
        return trackConfigs[position]
    }

    override fun getCount(): Int {
        return trackConfigs.size
    }

    override fun getItemId(position: Int): Long {
        return getItem(position).id
    }

    fun removeAt(position: Int) {
        _trackConfigs.removeAt(position)
        notifyDataSetChanged()
    }

    fun add(config: RecordingConfig.InputTrackConfig) {
        _trackConfigs.add(config)
        notifyDataSetChanged()
    }

    fun replaceAll(configs: Collection<RecordingConfig.InputTrackConfig>) {
        _trackConfigs.clear()
        _trackConfigs.addAll(configs)
        notifyDataSetChanged()
    }

    private fun updateTrackById(id: Long, updater: (RecordingConfig.InputTrackConfig) -> RecordingConfig.InputTrackConfig) {
        val position = _trackConfigs.indexOfFirst { it.id == id }
        if (position == -1) {
            // a late UI callback for a track that was removed in the meantime
            Log.w(javaClass.name, "Ignoring update of removed track $id")
            return
        }
        _trackConfigs[position] = _trackConfigs[position].let(updater)
    }

    override fun getView(
        position: Int,
        convertView: View?,
        parent: ViewGroup
    ): View {
        val view = convertView ?: createView(parent)
        val track = getItem(position)

        val labelEdit = view.findViewById<EditText>(R.id.settings_track_label)
        val leftSourceSpinner = view.findViewById<Spinner>(R.id.settings_track_left_source_spinner)
        val rightSourceSpinner = view.findViewById<Spinner>(R.id.settings_track_right_source_spinner)

        // a recycled view still has the listeners for the track it showed before; they must not see the
        // values of this track being set
        (view.getTag(R.id.settings_track_holder_tag) as TrackViewHolder?)?.let { previousHolder ->
            labelEdit.removeTextChangedListener(previousHolder.labelWatcher)
        }
        leftSourceSpinner.onItemSelectedListener = null
        rightSourceSpinner.onItemSelectedListener = null

        // setting the text resets the cursor and scrolls to it
        if (labelEdit.text.toString() != track.label) {
            labelEdit.setText(track.label)
        }

        showAvailableChannels(leftSourceSpinner)
        leftSourceSpinner.setSelectedItemByPredicate<Channel> { it == track.leftOrMonoDeviceChannel }

        val rightGroup = view.findViewById<View>(R.id.settings_track_right_source_group)
        if (track.rightDeviceChannel == null) {
            rightGroup.visibility = View.INVISIBLE
        } else {
            rightGroup.visibility = View.VISIBLE

            showAvailableChannels(rightSourceSpinner)
            rightSourceSpinner.setSelectedItemByPredicate<Channel> { it == track.rightDeviceChannel }
        }

        view.findViewById<Button>(R.id.settings_track_delete_button).setOnClickListener {
            removeAt(position)
        }

        val labelWatcher = object : TextWatcher {
            override fun afterTextChanged(s: Editable) {
                updateTrackById(track.id) { it.copy(label = s.toString()) }
            }

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {

            }

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {

            }
        }
        labelEdit.addTextChangedListener(labelWatcher)
        leftSourceSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                updateTrackById(track.id) { it.copy(leftOrMonoDeviceChannel = parent.getItemAtPosition(position) as Channel) }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {

            }
        }
        if (track.rightDeviceChannel != null) {
            rightSourceSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                    updateTrackById(track.id) { it.copy(rightDeviceChannel = parent.getItemAtPosition(position) as Channel) }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {

                }
            }
        }

        view.setTag(R.id.settings_track_holder_tag, TrackViewHolder(track.id, labelWatcher))

        return view
    }

    private fun showAvailableChannels(spinner: Spinner) {
        val adapter = spinner.adapter as? SourceChannelAdapter
            ?: SourceChannelAdapter(spinner.context).also { spinner.adapter = it }
        adapter.channelMask = channelMask
    }

    private class SourceChannelAdapter(context: Context) : BaseAdapter() {
        private val layoutInflater = LayoutInflater.from(context)

        var channelMask: ChannelMask = ChannelMask.EMPTY
            set(value) {
                if (field != value) {
                    field = value
                    // the spinner caches the number of channels
                    notifyDataSetChanged()
                }
            }

        override fun getCount(): Int {
            return channelMask.count
        }

        override fun getItem(position: Int): Channel? {
            return channelMask.channels.drop(position).firstOrNull()
        }

        override fun getItemId(position: Int): Long {
            if (position < 0) {
                return Long.MIN_VALUE
            }
            
            return getItem(position)?.number?.toLong() ?: 0L
        }

        override fun getView(
            position: Int,
            convertView: View?,
            parent: ViewGroup?
        ): View? {
            val view = convertView as? TextView ?: layoutInflater.inflate(R.layout.view_spinner_text, parent, false) as View
            view.findViewById<TextView>(R.id.util_spinner_label).text = getItem(position).toString()
            return view
        }

        override fun getDropDownView(
            position: Int,
            convertView: View?,
            parent: ViewGroup?
        ): View? {
            return getView(position, convertView, parent)
        }

        override fun hasStableIds(): Boolean {
            return true
        }
    }

    private class TrackViewHolder(
        val id: Long,
        val labelWatcher: TextWatcher,
    )
}