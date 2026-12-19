package io.github.tmarsteel.hqrecorder.ui.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.view.MenuProvider
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import io.github.tmarsteel.hqrecorder.MainActivity
import io.github.tmarsteel.hqrecorder.R
import io.github.tmarsteel.hqrecorder.databinding.FragmentSettingsBinding
import io.github.tmarsteel.hqrecorder.recording.Channel
import io.github.tmarsteel.hqrecorder.recording.ChannelMask
import io.github.tmarsteel.hqrecorder.recording.RecordingConfig
import io.github.tmarsteel.hqrecorder.recording.usb.UsbAudioDevices
import io.github.tmarsteel.hqrecorder.recording.usb.UsbDeviceId
import io.github.tmarsteel.hqrecorder.ui.RecordingConfigViewModel
import io.github.tmarsteel.hqrecorder.ui.StringSpinnerAdapter
import io.github.tmarsteel.hqrecorder.util.humanLabel
import io.github.tmarsteel.hqrecorder.util.items
import io.github.tmarsteel.hqrecorder.util.makeSnackbar
import io.github.tmarsteel.hqrecorder.util.setSelectedItemByPredicate
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.DecimalFormat

class SettingsFragment : Fragment(), MenuProvider {
    private var _binding: FragmentSettingsBinding? = null

    // This property is only valid between onCreateView and
    // onDestroyView.
    private val binding get() = _binding!!

    private var audioManager: AudioManager? = null
    private lateinit var usbAudioDevices: UsbAudioDevices
    private var loadCapabilitiesJob: Job? = null

    /** the device that was selected when it was disconnected, gets selected again when it is reconnected */
    private var disconnectedUsbDevice: UsbDeviceId? = null
    private val selectedInput: InputOption?
        get() = binding.settingsAudioDeviceSpinner.selectedItem as InputOption?

    private val recordingConfigViewModel: RecordingConfigViewModel by activityViewModels()
    private lateinit var audioDeviceAdapter: StringSpinnerAdapter<InputOption>
    private lateinit var samplingRateAdapter: StringSpinnerAdapter<Int>
    private lateinit var sampleEncodingAdapter: StringSpinnerAdapter<SampleEncoding>
    private lateinit var trackConfigAdapter: TrackConfigAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        usbAudioDevices = UsbAudioDevices(requireContext().applicationContext)
        audioDeviceAdapter = StringSpinnerAdapter(
            context = requireContext(),
            labelGetter = { it.getLabel(requireContext()) },
            idMapper = { _, d -> d.id },
        )
        samplingRateAdapter = StringSpinnerAdapter(
            context = requireContext(),
            labelGetter = { FREQUENCY_FORMAT.format(it) },
            idMapper = { _, sr -> sr.toLong() },
        )
        sampleEncodingAdapter = StringSpinnerAdapter<SampleEncoding>(
            context = requireContext(),
            labelGetter = SampleEncoding::text,
            idMapper = { _, bd -> bd.encodingValue.toLong() },
        )
        trackConfigAdapter = TrackConfigAdapter(requireContext())

        super.onCreate(savedInstanceState)
    }

    override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
        menuInflater.inflate(R.menu.settings_action_bar, menu)
    }

    override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
        when (menuItem.itemId) {
            R.id.action_apply_settings -> {
                val config = buildModelFromView()
                if (config == null) {
                    makeSnackbar(binding.root, R.string.settings_incomplete, Snackbar.LENGTH_LONG).show()
                } else {
                    (requireActivity() as MainActivity).updateRecordingConfig(config)
                }
                return true
            }
        }

        return false
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        val root: View = binding.root

        binding.settingsAudioDeviceSpinner.adapter = audioDeviceAdapter
        binding.settingsSamplingRateSpinner.adapter = samplingRateAdapter
        binding.settingsSampleEncodingSpinner.adapter = sampleEncodingAdapter
        binding.settingsSampleEncodingSpinner.setSelectedItemByPredicate<SampleEncoding> { it  == SampleEncoding.FOUR_BYTES_INTEGER }

        audioManager = requireContext().getSystemService<AudioManager>()
            ?: run {
                makeSnackbar(binding.root, R.string.error_no_audio_manager, Snackbar.LENGTH_LONG).show()
                return root
            }

        binding.settingsAudioDeviceSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>,
                view: View?,
                position: Int,
                id: Long
            ) {
                val input = parent.adapter.getItem(position) as InputOption
                showCapabilities(input)
                loadCapabilitiesJob?.cancel()
                if (input is InputOption.Usb && input.capabilities == null) {
                    startLoadingCapabilities(input)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {

            }
        }

        audioDeviceAdapter.clear()
        audioDeviceCallback.onAudioDevicesAdded(audioManager!!.getDevices(AudioManager.GET_DEVICES_INPUTS))
        audioManager!!.registerAudioDeviceCallback(audioDeviceCallback, null)
        refreshUsbDevices()
        ContextCompat.registerReceiver(
            requireContext(),
            usbDeviceReceiver,
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            },
            // these can only be sent by the system anyway
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        binding.settingsAddMonoTrack.setOnClickListener(this::addMonoTrack)
        binding.settingsAddStereoTrack.setOnClickListener(this::addStereoTrack)
        trackConfigAdapter = TrackConfigAdapter(requireContext())
        binding.settingsTracksList.adapter = trackConfigAdapter

        updateViewWithCurrentViewModel()

        return root
    }

    override fun onStart() {
        super.onStart()

        activity?.addMenuProvider(this)
    }

    override fun onResume() {
        super.onResume()

        // the answer to the request for permission doesn't arrive if the app was terminated in the meantime
        (selectedInput as? InputOption.Usb)
            ?.takeIf { it.capabilities == null && usbAudioDevices.hasPermission(it.device) }
            ?.let(::startLoadingCapabilities)
    }

    override fun onStop() {
        super.onStop()

        activity?.removeMenuProvider(this)
    }

    private fun updateViewWithCurrentViewModel() {
        recordingConfigViewModel.config?.let { currentConfig ->
            binding.settingsAudioDeviceSpinner.setSelectedItemByPredicate<InputOption> { it.isSelectedIn(currentConfig) }
            binding.settingsSamplingRateSpinner.setSelectedItemByPredicate<Int> { it == currentConfig.samplingRate }
            binding.settingsSampleEncodingSpinner.setSelectedItemByPredicate<SampleEncoding> { it.encodingValue == currentConfig.encoding }
            selectedInput?.capabilities?.let { trackConfigAdapter.channelMask = it.channelMask }

            trackConfigAdapter.clear()
            trackConfigAdapter.addAll(currentConfig.tracks)
        }
    }

    /**
     * Fills everything that depends on the selected device
     */
    private fun showCapabilities(input: InputOption) {
        val capabilities = input.capabilities
        samplingRateAdapter.clear()
        samplingRateAdapter.addAll(capabilities?.sampleRates.orEmpty())
        binding.settingsSamplingRateSpinner.setSelectedItemByPredicate<Int> { it == recordingConfigViewModel.config?.samplingRate }

        sampleEncodingAdapter.clear()
        enumValues<SampleEncoding>()
            .filter { it.encodingValue in capabilities?.encodings.orEmpty() }
            .sortedBy { it.ordinal }
            .forEach { sampleEncodingAdapter.add(it) }
        binding.settingsSampleEncodingSpinner.setSelectedItemByPredicate<SampleEncoding> { it.encodingValue == recordingConfigViewModel.config?.encoding }

        // the channels that are already set must not get lost just because the capabilities aren't known yet
        capabilities?.let { trackConfigAdapter.channelMask = it.channelMask }
    }

    private fun startLoadingCapabilities(input: InputOption.Usb) {
        loadCapabilitiesJob?.cancel()
        loadCapabilitiesJob = viewLifecycleOwner.lifecycleScope.launch { loadCapabilities(input) }
    }

    private suspend fun loadCapabilities(input: InputOption.Usb) {
        if (!usbAudioDevices.requestPermission(input.device)) {
            makeSnackbar(binding.root, R.string.usb_no_permission, Snackbar.LENGTH_LONG).show()
            return
        }
        val capabilities = usbAudioDevices.getCapabilities(input.device)
        if (capabilities == null) {
            makeSnackbar(binding.root, R.string.usb_not_usable, Snackbar.LENGTH_LONG).show()
            return
        }
        input.capabilities = capabilities
        if (selectedInput === input) {
            showCapabilities(input)
        }
    }

    private fun refreshUsbDevices() {
        val devices = usbAudioDevices.list()
        val deviceNames = devices.map { it.deviceName }
        val currentOptions = audioDeviceAdapter.items().filterIsInstance<InputOption.Usb>().toList()
        val removedOptions = currentOptions.filter { it.device.deviceName !in deviceNames }
        (selectedInput as? InputOption.Usb)?.takeIf { it in removedOptions }?.let { disconnectedUsbDevice = UsbDeviceId(it.device) }
        removedOptions.forEach(audioDeviceAdapter::remove)
        val currentNames = currentOptions.map { it.device.deviceName }
        audioDeviceAdapter.addAll(devices.filter { it.deviceName !in currentNames }.map(InputOption::Usb))
        audioDeviceAdapter.sort(InputOption::compareTo)

        val reconnectedDevice = devices.find { UsbDeviceId(it) == disconnectedUsbDevice }
        if (reconnectedDevice != null) {
            disconnectedUsbDevice = null
            // in the meantime another device was selected automatically, which can have changed the tracks
            updateViewWithCurrentViewModel()
        }
    }

    private val usbDeviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshUsbDevices()
        }
    }

    private val nextTrackId: Long get()= (trackConfigAdapter.trackConfigs.maxOfOrNull { it.id } ?: 0L) + 1L
    private val nextTrackFirstChannel: Channel get() {
        val channelsInUse = trackConfigAdapter.trackConfigs
            .flatMap {
                sequenceOf(it.leftOrMonoDeviceChannel, it.rightDeviceChannel).filterNotNull()
            }
            .fold(ChannelMask.EMPTY) { mask, channel -> mask + channel }

        val availableChannels = selectedInput?.capabilities?.channelMask?.channels
        return (availableChannels ?: Channel.all)
            .filter { it !in channelsInUse }
            .firstOrNull()
            ?: availableChannels?.firstOrNull()
            ?: Channel.FIRST
    }

    fun addMonoTrack(button: View?) {
        val id = nextTrackId
        trackConfigAdapter.add(RecordingConfig.InputTrackConfig(
            id,
            "Track $id",
            nextTrackFirstChannel,
            null,
        ))
    }

    fun addStereoTrack(button: View?) {
        val id = nextTrackId
        val leftChannel = nextTrackFirstChannel
        val potentialRightChannel = try {
            Channel(leftChannel.number + 1)
        } catch (_: IllegalArgumentException) {
            leftChannel
        }
        val rightChannel = potentialRightChannel.takeIf { it in (selectedInput?.capabilities?.channelMask?.channels ?: Channel.all) } ?: leftChannel
        trackConfigAdapter.add(RecordingConfig.InputTrackConfig(
            id,
            "Track $id",
            leftChannel,
            rightChannel
        ))
    }

    /** @return null if something isn't selected, e.g. because the capabilities of the device aren't known yet */
    private fun buildModelFromView(): RecordingConfig? {
        val input = selectedInput ?: return null
        val androidDevice = (input as? InputOption.Android)?.device
        return RecordingConfig(
            deviceAddress = androidDevice?.address ?: RecordingConfig.INITIAL.deviceAddress,
            deviceId = androidDevice?.id ?: RecordingConfig.INITIAL.deviceId,
            channelMask = input.capabilities?.channelMask ?: return null,
            samplingRate = binding.settingsSamplingRateSpinner.selectedItem as Int? ?: return null,
            encoding = (binding.settingsSampleEncodingSpinner.selectedItem as SampleEncoding?)?.encodingValue ?: return null,
            tracks = trackConfigAdapter.trackConfigs.toMutableList(),
            usbDevice = (input as? InputOption.Usb)?.let { UsbDeviceId(it.device) },
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        audioManager?.let {
            it.unregisterAudioDeviceCallback(audioDeviceCallback)
            requireContext().unregisterReceiver(usbDeviceReceiver)
        }
        _binding = null
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            addedDevices.forEach { newDevice ->
                if (!newDevice.isSource) {
                    return
                }
                Log.i(javaClass.name, "Input device ${newDevice.productName} (${newDevice.humanLabel}): " +
                    "channel index masks ${newDevice.channelIndexMasks.joinToString { "0x" + it.toString(16) }}, " +
                    "channel masks ${newDevice.channelMasks.joinToString { "0x" + it.toString(16) }}, " +
                    "channel counts ${newDevice.channelCounts.joinToString()}"
                )
                for (channelMask in ChannelMask.getUniqueMasksFor(newDevice)) {
                    audioDeviceAdapter.add(InputOption.Android(newDevice, channelMask))
                }
            }
            audioDeviceAdapter.sort(InputOption::compareTo)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val removedDeviceIds = removedDevices.map { it.id }.toSet()
            (0 until audioDeviceAdapter.count)
                .asSequence()
                .mapNotNull { audioDeviceAdapter.getItem(it) as? InputOption.Android }
                .filter { it.device.id in removedDeviceIds }
                .toList()
                .forEach(audioDeviceAdapter::remove)
        }
    }

    companion object {
        val FREQUENCY_FORMAT = (DecimalFormat.getInstance() as DecimalFormat).also {
            it.applyPattern("##,### Hz")
        }
    }

    enum class SampleEncoding(val text: String, val encodingValue: Int) {
        ONE_BYTE("8", AudioFormat.ENCODING_PCM_8BIT),
        TWO_BYTES("16", AudioFormat.ENCODING_PCM_16BIT),
        THREE_BYTES("24", AudioFormat.ENCODING_PCM_24BIT_PACKED),
        FOUR_BYTES_INTEGER("32", AudioFormat.ENCODING_PCM_32BIT),
        FOUR_BYTES_FLOAT("32 Float", AudioFormat.ENCODING_PCM_FLOAT),
        ;
    }
}