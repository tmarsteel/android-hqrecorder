package io.github.tmarsteel.hqrecorder.ui.recordings

import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.PopupMenu
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import io.github.tmarsteel.hqrecorder.R
import io.github.tmarsteel.hqrecorder.databinding.FragmentRecordingsBinding
import io.github.tmarsteel.hqrecorder.library.HierarchyExporter
import io.github.tmarsteel.hqrecorder.library.ProjectNode
import io.github.tmarsteel.hqrecorder.library.TakeNode
import io.github.tmarsteel.hqrecorder.library.MediaStoreRecordings
import io.github.tmarsteel.hqrecorder.library.RecordingLibrary
import io.github.tmarsteel.hqrecorder.library.RecordingNode
import io.github.tmarsteel.hqrecorder.library.RecordingTree
import io.github.tmarsteel.hqrecorder.library.SessionNode
import io.github.tmarsteel.hqrecorder.library.TrackNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RecordingsFragment : Fragment(), RecordingTreeAdapter.Listener {

    private var _binding: FragmentRecordingsBinding? = null

    // This property is only valid between onCreateView and
    // onDestroyView.
    private val binding get() = _binding!!

    private lateinit var treeAdapter: RecordingTreeAdapter
    private var refreshJob: Job? = null
    private var exportJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentRecordingsBinding.inflate(inflater, container, false)

        treeAdapter = RecordingTreeAdapter(requireContext(), this)
        binding.recordingsTrackList.adapter = treeAdapter
        binding.recordingsNoItemsInfo.visibility = View.INVISIBLE

        return binding.root
    }

    override fun onResume() {
        super.onResume()

        // takes could have been recorded since the last time, so always refresh
        triggerRefresh()
    }

    private fun triggerRefresh() {
        refreshJob?.cancel()
        if (treeAdapter.count == 0) {
            binding.recordingsLoadingBar.visibility = View.VISIBLE
        }

        val context = requireContext().applicationContext
        refreshJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    RecordingTree.load(context)
                }
                val currentProject = loaded.projects.firstOrNull { it.name.equals(loaded.currentProject, ignoreCase = true) }
                val currentSession = currentProject?.sessions?.firstOrNull { it.name.equals(loaded.currentSession, ignoreCase = true) }
                treeAdapter.setTree(
                    loaded.projects,
                    currentSession?.key,
                    expandByDefault = listOfNotNull(currentProject?.key),
                )

                val isEmpty = loaded.projects.all { it.allTracks.isEmpty() }
                binding.recordingsNoItemsInfo.visibility = if (isEmpty) View.VISIBLE else View.INVISIBLE
            }
            catch (e: CancellationException) {
                throw e
            }
            catch (e: Exception) {
                Log.e(javaClass.name, "Failed to load recordings", e)
                Snackbar.make(binding.root, R.string.recordings_load_failed, Snackbar.LENGTH_LONG).show()
            }
            finally {
                _binding?.recordingsLoadingBar?.visibility = View.INVISIBLE
            }
        }
    }

    override fun onShare(node: RecordingNode) {
        if (node.allTracks.isEmpty()) {
            Snackbar.make(binding.root, R.string.recordings_export_nothing, Snackbar.LENGTH_SHORT).show()
            return
        }
        if (exportJob?.isActive == true) {
            return
        }

        val context = requireContext()
        val progressDialog = if (node is TrackNode) null else ExportProgressDialog(node)
        exportJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val shareIntent = HierarchyExporter.buildShareIntent(context.applicationContext, node) { done, total ->
                    progressDialog?.postProgress(done, total)
                }
                progressDialog?.dismiss()
                startActivity(Intent.createChooser(
                    shareIntent,
                    getString(R.string.recordings_item_share_choosertitle, node.name),
                ))
            }
            catch (e: CancellationException) {
                throw e
            }
            catch (e: HierarchyExporter.InsufficientSpaceException) {
                Snackbar.make(
                    binding.root,
                    getString(R.string.recordings_export_no_space, Formatter.formatShortFileSize(context, e.bytesRequired)),
                    Snackbar.LENGTH_LONG,
                ).show()
            }
            catch (e: Exception) {
                Log.e(javaClass.name, "Failed to export ${node.path}", e)
                Snackbar.make(binding.root, R.string.recordings_export_failed, Snackbar.LENGTH_LONG).show()
            }
            finally {
                progressDialog?.dismiss()
            }
        }
        progressDialog?.show()
    }

    override fun onLongPress(node: RecordingNode, anchor: View) {
        val deleteLabel = when (node) {
            is ProjectNode -> R.string.recordings_delete_project
            is SessionNode -> R.string.recordings_delete_session
            is TakeNode -> R.string.recordings_delete_take
            is TrackNode -> return
        }
        PopupMenu(requireContext(), anchor, Gravity.END).apply {
            menu.add(deleteLabel).setOnMenuItemClickListener {
                confirmDelete(node)
                true
            }
            show()
        }
    }

    private fun confirmDelete(node: RecordingNode) {
        val title = when (node) {
            is ProjectNode -> R.string.recordings_delete_project_title
            is SessionNode -> R.string.recordings_delete_session_title
            is TakeNode -> R.string.recordings_delete_take_title
            is TrackNode -> return
        }
        val contents = when (node) {
            is ProjectNode -> {
                val nTakes = node.sessions.sumOf { it.takes.size }
                listOf(
                    resources.getQuantityString(R.plurals.recordings_project_summary, node.sessions.size, node.sessions.size),
                    resources.getQuantityString(R.plurals.recordings_session_summary, nTakes, nTakes),
                )
            }
            is SessionNode -> listOf(resources.getQuantityString(R.plurals.recordings_session_summary, node.takes.size, node.takes.size))
            is TakeNode -> listOf(resources.getQuantityString(R.plurals.recordings_take_summary, node.tracks.size, node.tracks.size))
            is TrackNode -> return
        }
        val message = if (node.allTracks.isEmpty() && node.children.isEmpty()) {
            getString(R.string.recordings_delete_confirm_empty)
        } else {
            getString(R.string.recordings_delete_confirm, contents.joinToString(", "))
        }

        AlertDialog.Builder(requireContext())
            .setTitle(getString(title, node.name))
            .setMessage(message)
            .setPositiveButton(R.string.recordings_delete_confirm_button) { _, _ -> delete(node) }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun delete(node: RecordingNode) {
        val context = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val nFailed = try {
                withContext(Dispatchers.IO) {
                    MediaStoreRecordings.delete(context, RecordingLibrary.get(context), node)
                }
            }
            catch (e: CancellationException) {
                throw e
            }
            catch (e: Exception) {
                Log.e(javaClass.name, "Failed to delete ${node.path}", e)
                -1
            }
            _binding?.let { binding ->
                val message = if (nFailed == 0) {
                    getString(R.string.recordings_deleted, node.name)
                } else {
                    getString(R.string.recordings_delete_failed)
                }
                Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
            }
            triggerRefresh()
        }
    }

    private inner class ExportProgressDialog(node: RecordingNode) {
        private val progressBar = ProgressBar(requireContext(), null, android.R.attr.progressBarStyleHorizontal).apply {
            max = PROGRESS_MAX
            isIndeterminate = true
        }
        private val progressText = TextView(requireContext())
        private val dialog: AlertDialog = AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.recordings_export_title, node.name))
            .setView(LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                val padding = resources.getDimensionPixelSize(R.dimen.activity_horizontal_margin)
                setPadding(padding, padding, padding, 0)
                addView(progressBar)
                addView(progressText)
            })
            .setNegativeButton(R.string.dialog_cancel) { _, _ -> exportJob?.cancel() }
            .setCancelable(false)
            .create()

        fun show() = dialog.show()
        fun dismiss() = dialog.dismiss()

        /** may be called from any thread */
        fun postProgress(bytesDone: Long, bytesTotal: Long) {
            progressBar.post {
                progressBar.isIndeterminate = bytesTotal <= 0
                if (bytesTotal > 0) {
                    progressBar.progress = ((bytesDone * PROGRESS_MAX) / bytesTotal).toInt()
                }
                progressText.text = progressText.context.getString(
                    R.string.recordings_export_progress,
                    Formatter.formatShortFileSize(progressText.context, bytesDone),
                    Formatter.formatShortFileSize(progressText.context, bytesTotal),
                )
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private companion object {
        const val PROGRESS_MAX = 1000
    }
}
