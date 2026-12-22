package badfox.logic.mymic

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import badfox.logic.neoui.NeoScreenItem
import badfox.logic.neoui.NeoScreenNavigatorView
import badfox.logic.neoui.NeoTopBarView
import badfox.logic.neoui.applyNeoSystemBarInsets

/**
 * Controls phone microphone capture, channel format and automatic discovery of MYMIC Receiver over Wi-Fi.
 */
class MainActivity : AppCompatActivity() {
    private enum class Screen {
        MICROPHONE,
        CONNECTION,
    }

    private lateinit var uiSettings: UiSettings
    private lateinit var neoTopBar: NeoTopBarView
    private lateinit var bottomNavigator: NeoScreenNavigatorView
    private lateinit var microphoneScreen: View
    private lateinit var connectionScreen: View
    private lateinit var micStatusText: TextView
    private lateinit var micAddressText: TextView
    private lateinit var micAddressHintText: TextView
    private lateinit var micToggleButton: Button
    private lateinit var channelModeGroup: RadioGroup
    private lateinit var monoChannelRadioButton: RadioButton
    private lateinit var stereoChannelRadioButton: RadioButton
    private lateinit var audioFormatValueText: TextView
    private lateinit var audioFormatStatusText: TextView

    private var selectedScreen = Screen.MICROPHONE
    private var selectedChannelCount = MicStreamService.DEFAULT_CHANNEL_COUNT
    private var stereoCaptureSupported: Boolean? = null
    private var stateReceiverRegistered = false
    private var isUpdatingChannelMode = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            renderState()
        }
    }

    private val microphonePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                requestLocalNetworkPermission()
            } else {
                Toast.makeText(this, R.string.permission_microphone_required, Toast.LENGTH_LONG).show()
            }
        }

    private val localNetworkPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startMicrophoneService()
            } else {
                Toast.makeText(this, R.string.permission_local_network_required, Toast.LENGTH_LONG).show()
            }
        }

    /**
     * Applies the saved NeoUI language and theme before activity resources are created.
     */
    override fun attachBaseContext(newBase: Context) {
        val configuration = Configuration(newBase.resources.configuration)
        UiSettings(newBase).applyToConfiguration(configuration)
        super.attachBaseContext(newBase.createConfigurationContext(configuration))
    }

    /**
     * Inflates the NeoUI screen, binds microphone controls and renders the initial service state.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applyNeoSystemBarInsets(findViewById(R.id.mainRoot))

        uiSettings = UiSettings(this)
        selectedScreen = savedInstanceState?.getString(KEY_SELECTED_SCREEN)
            ?.let { runCatching { Screen.valueOf(it) }.getOrNull() }
            ?: Screen.MICROPHONE
        selectedChannelCount = getSharedPreferences(AUDIO_PREFERENCES_NAME, MODE_PRIVATE)
            .getInt(KEY_CHANNEL_COUNT, MicStreamService.DEFAULT_CHANNEL_COUNT)

        bindViews()
        bindActions()
        renderTopBar()
        renderBottomNavigator()
        renderScreen()
        renderAddress()
        renderAudioFormat()
        renderState()
    }

    /**
     * Registers for foreground-service state updates while the activity is visible.
     */
    override fun onStart() {
        super.onStart()
        if (!stateReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                stateReceiver,
                IntentFilter(MicStreamService.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            stateReceiverRegistered = true
        }
        renderState()
        renderAddress()
        renderAudioFormat()
    }

    /**
     * Unregisters the service-state receiver when the activity leaves the started state.
     */
    override fun onStop() {
        if (stateReceiverRegistered) {
            unregisterReceiver(stateReceiver)
            stateReceiverRegistered = false
        }
        super.onStop()
    }

    /**
     * Saves the selected navigation screen across activity recreation.
     */
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_SELECTED_SCREEN, selectedScreen.name)
        super.onSaveInstanceState(outState)
    }

    /**
     * Resolves the views declared by the MYMIC activity layout.
     */
    private fun bindViews() {
        neoTopBar = findViewById(R.id.neoTopBar)
        bottomNavigator = findViewById(R.id.bottomNavigator)
        microphoneScreen = findViewById(R.id.microphoneScreen)
        connectionScreen = findViewById(R.id.connectionScreen)
        micStatusText = findViewById(R.id.micStatusText)
        micAddressText = findViewById(R.id.micAddressText)
        micAddressHintText = findViewById(R.id.micAddressHintText)
        micToggleButton = findViewById(R.id.micToggleButton)
        channelModeGroup = findViewById(R.id.channelModeGroup)
        monoChannelRadioButton = findViewById(R.id.monoChannelRadioButton)
        stereoChannelRadioButton = findViewById(R.id.stereoChannelRadioButton)
        audioFormatValueText = findViewById(R.id.audioFormatValueText)
        audioFormatStatusText = findViewById(R.id.audioFormatStatusText)

        channelModeGroup.check(
            if (selectedChannelCount == 2) {
                R.id.stereoChannelRadioButton
            } else {
                R.id.monoChannelRadioButton
            },
        )
    }

    /**
     * Connects screen actions to microphone service, channel selection and Android Wi-Fi settings.
     */
    private fun bindActions() {
        micToggleButton.setOnClickListener {
            if (MicStreamService.isRunning) {
                stopMicrophoneService()
            } else {
                requestMicrophonePermission()
            }
        }
        findViewById<Button>(R.id.refreshAddressButton).setOnClickListener {
            renderAddress()
        }
        findViewById<Button>(R.id.openWifiSettingsButton).setOnClickListener {
            openWifiSettings()
        }
        channelModeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingChannelMode) return@setOnCheckedChangeListener

            val channelCount = if (checkedId == R.id.stereoChannelRadioButton) 2 else 1
            if (channelCount == 2 &&
                hasMicrophonePermission() &&
                !MicStreamService.isRunning &&
                !checkStereoCaptureSupport()
            ) {
                selectedChannelCount = MicStreamService.DEFAULT_CHANNEL_COUNT
                isUpdatingChannelMode = true
                channelModeGroup.check(R.id.monoChannelRadioButton)
                isUpdatingChannelMode = false
                getSharedPreferences(AUDIO_PREFERENCES_NAME, MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_CHANNEL_COUNT, selectedChannelCount)
                    .apply()
                Toast.makeText(this, R.string.mic_capture_format_unsupported, Toast.LENGTH_LONG).show()
                renderAudioFormat()
                return@setOnCheckedChangeListener
            }

            selectedChannelCount = channelCount
            getSharedPreferences(AUDIO_PREFERENCES_NAME, MODE_PRIVATE)
                .edit()
                .putInt(KEY_CHANNEL_COUNT, selectedChannelCount)
                .apply()

            if (selectedChannelCount == 2) {
                stereoCaptureSupported = if (MicStreamService.isRunning) null else true
            }

            if (MicStreamService.isRunning) {
                updateMicrophoneChannelCount()
            }
            renderAudioFormat()
            renderState()
        }
    }

    /**
     * Configures the application identity and the standard NeoUI theme and language controls.
     */
    private fun renderTopBar() {
        neoTopBar.setAppInfo(
            title = getString(R.string.app_name),
            subtitle = getString(R.string.android_client),
            version = BuildConfig.VERSION_NAME,
            iconResId = R.drawable.ic_mic,
        )
        uiSettings.bindTopBarUi(neoTopBar) {
            uiSettings.applyAppCompatNightMode()
            recreate()
        }
    }

    /**
     * Configures the NeoUI bottom navigator for the microphone and connection screens.
     */
    private fun renderBottomNavigator() {
        bottomNavigator.setItems(
            items = listOf(
                NeoScreenItem(
                    value = Screen.MICROPHONE,
                    title = getString(R.string.nav_microphone),
                    iconResId = R.drawable.ic_mic,
                ),
                NeoScreenItem(
                    value = Screen.CONNECTION,
                    title = getString(R.string.nav_connection),
                    iconResId = R.drawable.ic_nav_connection,
                ),
            ),
            selectedValue = selectedScreen,
            placement = NeoScreenNavigatorView.Placement.BOTTOM,
        ) { screen ->
            selectedScreen = screen
            renderScreen()
        }
    }

    /**
     * Displays the selected screen and updates the navigator selection.
     */
    private fun renderScreen() {
        microphoneScreen.visibility = if (selectedScreen == Screen.MICROPHONE) View.VISIBLE else View.GONE
        connectionScreen.visibility = if (selectedScreen == Screen.CONNECTION) View.VISIBLE else View.GONE
        bottomNavigator.select(selectedScreen)
    }

    /**
     * Displays IPv4 subnets assigned to active Wi-Fi networks.
     */
    private fun renderAddress() {
        val networks = WifiNetworkAddress.getDisplayNetworks(this)
        micAddressText.text = if (networks.isEmpty()) {
            getString(R.string.mic_address_not_found)
        } else {
            networks.joinToString("\n")
        }
        micAddressHintText.text = getString(R.string.mic_address_hint, MicStreamService.PORT)
    }

    /**
     * Renders the selected channel layout and the current stereo capture capability state.
     */
    private fun renderAudioFormat() {
        audioFormatValueText.setText(
            if (selectedChannelCount == 2) {
                R.string.mic_format_stereo_value
            } else {
                R.string.mic_format_mono_value
            },
        )
        audioFormatStatusText.text = when {
            MicStreamService.isFormatSwitching -> getString(R.string.mic_stereo_switching)
            selectedChannelCount == 1 -> getString(R.string.mic_stereo_mono_selected)
            stereoCaptureSupported == true -> getString(R.string.mic_stereo_supported)
            stereoCaptureSupported == false -> getString(R.string.mic_stereo_unsupported)
            hasMicrophonePermission() -> getString(R.string.mic_stereo_checking)
            else -> getString(R.string.mic_stereo_permission_hint)
        }
        audioFormatStatusText.setTextColor(
            ContextCompat.getColor(
                this,
                if (selectedChannelCount == 2 && stereoCaptureSupported == false) {
                    R.color.status_error
                } else {
                    R.color.text_secondary
                },
            ),
        )
        stereoChannelRadioButton.isEnabled = stereoCaptureSupported != false
    }

    /**
     * Checks whether Android can initialize the selected 48 kHz PCM16 channel layout.
     */
    private fun checkStereoCaptureSupport(): Boolean {
        val supported = MicAudioFormat.isSupported(2)
        stereoCaptureSupported = supported
        if (!supported && selectedChannelCount == 2) {
            renderAudioFormat()
        }
        return supported
    }

    /**
     * Renders the microphone service state and its latest connection error.
     */
    private fun renderState() {
        val running = MicStreamService.isRunning
        val connected = MicStreamService.isReceiverConnected

        if (selectedChannelCount == 2 &&
            MicStreamService.activeChannelCount == 2 &&
            !MicStreamService.isFormatSwitching &&
            stereoCaptureSupported != true
        ) {
            stereoCaptureSupported = true
            renderAudioFormat()
        }

        if (MicStreamService.channelFormatError &&
            selectedChannelCount != MicStreamService.activeChannelCount
        ) {
            selectedChannelCount = MicStreamService.activeChannelCount
            getSharedPreferences(AUDIO_PREFERENCES_NAME, MODE_PRIVATE)
                .edit()
                .putInt(KEY_CHANNEL_COUNT, selectedChannelCount)
                .apply()
            isUpdatingChannelMode = true
            channelModeGroup.check(
                if (selectedChannelCount == 2) {
                    R.id.stereoChannelRadioButton
                } else {
                    R.id.monoChannelRadioButton
                },
            )
            isUpdatingChannelMode = false
            Toast.makeText(this, R.string.mic_capture_format_unsupported, Toast.LENGTH_LONG).show()
            renderAudioFormat()
        }

        micStatusText.text = when {
            MicStreamService.isFormatSwitching -> getString(R.string.mic_status_switching_format)
            MicStreamService.lastError != null -> getString(
                R.string.mic_status_error,
                MicStreamService.lastError,
            )
            connected -> getString(R.string.mic_status_connected)
            running -> getString(R.string.mic_status_waiting)
            else -> getString(R.string.mic_status_stopped)
        }
        micStatusText.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    MicStreamService.isFormatSwitching -> R.color.status_waiting
                    MicStreamService.lastError != null -> R.color.status_error
                    connected -> R.color.status_connected
                    running -> R.color.status_waiting
                    else -> R.color.status_stopped
                },
            ),
        )
        micToggleButton.setText(
            if (running) R.string.mic_action_stop else R.string.mic_action_start,
        )
    }

    /**
     * Requests microphone access before starting the foreground service from the visible activity.
     */
    private fun requestMicrophonePermission() {
        if (hasMicrophonePermission()) {
            requestLocalNetworkPermission()
        } else {
            microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /**
     * Requests Android local-network access before scanning IPv4 subnets for MYMIC Receiver.
     */
    private fun requestLocalNetworkPermission() {
        if (Build.VERSION.SDK_INT < ANDROID_17_API ||
            ContextCompat.checkSelfPermission(this, LOCAL_NETWORK_PERMISSION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            startMicrophoneService()
            return
        }

        localNetworkPermissionLauncher.launch(LOCAL_NETWORK_PERMISSION)
    }

    /**
     * Returns whether Android granted the application access to microphone input.
     */
    private fun hasMicrophonePermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /**
     * Checks the selected capture format and starts the foreground microphone client.
     */
    private fun startMicrophoneService() {
        if (!MicAudioFormat.isSupported(selectedChannelCount)) {
            if (selectedChannelCount == 2) {
                stereoCaptureSupported = false
                renderAudioFormat()
            }
            Toast.makeText(this, R.string.mic_capture_format_unsupported, Toast.LENGTH_LONG).show()
            return
        }

        if (selectedChannelCount == 2) {
            stereoCaptureSupported = true
            renderAudioFormat()
        }

        renderAddress()
        val intent = Intent(this, MicStreamService::class.java)
            .setAction(MicStreamService.ACTION_START)
            .putExtra(MicStreamService.EXTRA_CHANNEL_COUNT, selectedChannelCount)
        ContextCompat.startForegroundService(this, intent)
        renderState()
    }

    /**
     * Requests a new audio channel layout while keeping the foreground microphone service active.
     */
    private fun updateMicrophoneChannelCount() {
        val intent = Intent(this, MicStreamService::class.java)
            .setAction(MicStreamService.ACTION_UPDATE_CHANNEL_COUNT)
            .putExtra(MicStreamService.EXTRA_CHANNEL_COUNT, selectedChannelCount)
        startService(intent)
    }

    /**
     * Stops the microphone foreground service and releases its network and audio resources.
     */
    private fun stopMicrophoneService() {
        stopService(Intent(this, MicStreamService::class.java))
        renderState()
    }

    /**
     * Opens Android's Wi-Fi settings page.
     */
    private fun openWifiSettings() {
        try {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private companion object {
        const val KEY_SELECTED_SCREEN = "selected_screen"
        const val KEY_CHANNEL_COUNT = "channel_count"
        const val AUDIO_PREFERENCES_NAME = "mymic_audio"
        const val ANDROID_17_API = 37
        const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}
