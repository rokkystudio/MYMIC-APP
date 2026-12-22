package badfox.logic.mymic

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Captures phone microphone audio, discovers MYMIC Receiver on Wi-Fi and streams PCM audio through the selected Wi-Fi network.
 */
class MicStreamService : Service() {
    @Volatile
    private var isStopping = false

    @Volatile
    private var clientSocket: Socket? = null

    @Volatile
    private var activeAudioRecord: AudioRecord? = null

    @Volatile
    private var captureChannelCount = DEFAULT_CHANNEL_COUNT

    private var workerThread: Thread? = null

    @Volatile
    private var preferredReceiverAddress: String? = null

    /**
     * Creates the notification channel used by the foreground microphone service.
     */
    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    /**
     * Starts, stops or changes the channel layout of the foreground microphone client according to the incoming service action.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_UPDATE_CHANNEL_COUNT) {
            val requestedChannelCount = intent.getIntExtra(EXTRA_CHANNEL_COUNT, captureChannelCount)
            if (MicChannelMode.fromChannelCount(requestedChannelCount) == null) {
                lastError = "Unsupported microphone channel count: " + requestedChannelCount
                publishState()
                return START_NOT_STICKY
            }

            if (isRunning && requestedChannelCount != captureChannelCount) {
                captureChannelCount = requestedChannelCount
                isFormatSwitching = true
                channelFormatError = false
                updateNotification(getString(R.string.notification_reconfiguring))
                runCatching { activeAudioRecord?.stop() }
                publishState()
            }
            return START_NOT_STICKY
        }

        if (isRunning) return START_NOT_STICKY

        captureChannelCount = intent?.getIntExtra(EXTRA_CHANNEL_COUNT, DEFAULT_CHANNEL_COUNT)
            ?: DEFAULT_CHANNEL_COUNT
        if (MicChannelMode.fromChannelCount(captureChannelCount) == null) {
            lastError = "Unsupported microphone channel count: " + captureChannelCount
            stopSelf(startId)
            publishState()
            return START_NOT_STICKY
        }

        isStopping = false
        isRunning = true
        isReceiverConnected = false
        isFormatSwitching = false
        channelFormatError = false
        connectedReceiverAddress = null
        lastError = null
        startMicrophoneForeground()
        publishState()

        workerThread = Thread(::runClient, "MYMIC-Tcp-Audio-Client").apply {
            start()
        }
        return START_NOT_STICKY
    }

    /**
     * Releases active microphone capture and closes the receiver connection when Android destroys the foreground service.
     */
    override fun onDestroy() {
        isStopping = true
        runCatching { activeAudioRecord?.stop() }
        activeAudioRecord = null
        runCatching { clientSocket?.close() }
        clientSocket = null
        workerThread?.interrupt()
        isReceiverConnected = false
        connectedReceiverAddress = null
        isRunning = false
        isFormatSwitching = false
        publishState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    /**
     * Returns no binder because the activity observes service state through package-scoped broadcasts.
     */
    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Starts the service with the microphone foreground-service type and a persistent notification.
     */
    private fun startMicrophoneForeground() {
        val notification = buildNotification(getString(R.string.notification_waiting))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /**
     * Creates the Android notification channel for the persistent microphone status notification.
     */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /**
     * Builds the foreground notification and its stop action.
     */
    private fun buildNotification(status: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentTitle(getString(R.string.notification_title))
        .setContentText(status)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .addAction(
            android.R.drawable.ic_media_pause,
            getString(R.string.notification_action_stop),
            PendingIntent.getService(
                this,
                STOP_PENDING_INTENT_REQUEST,
                Intent(this, MicStreamService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .build()

    /**
     * Updates the notification after the receiver connection changes.
     */
    private fun updateNotification(status: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(status))
    }

    /**
     * Maintains one TCP session with MYMIC Receiver and retries discovery only after that session ends.
     */
    private fun runClient() {
        try {
            while (!isStopping) {
                var socket: Socket? = null
                try {
                    lastError = null
                    publishState()
                    socket = findReceiver(preferredReceiverAddress)
                    if (socket == null) {
                        waitBeforeReconnect()
                        continue
                    }

                    val requestedChannelCount = captureChannelCount
                    clientSocket = socket
                    preferredReceiverAddress = socket.inetAddress.hostAddress
                    sendClientHello(socket, requestedChannelCount)
                    isReceiverConnected = true
                    connectedReceiverAddress = socket.inetAddress.hostAddress
                    lastError = null
                    updateNotification(getString(R.string.notification_streaming))
                    publishState()

                    streamMicrophone(socket, requestedChannelCount)
                    if (!isStopping) {
                        lastError = getString(R.string.error_receiver_disconnected)
                    }
                } catch (exception: AudioCaptureFormatException) {
                    if (!isStopping) {
                        lastError = exception.localizedMessage ?: exception.javaClass.simpleName
                        publishState()
                    }
                } catch (_: InterruptedException) {
                } catch (exception: Exception) {
                    if (!isStopping && !isFormatSwitching) {
                        lastError = exception.localizedMessage ?: exception.javaClass.simpleName
                    }
                } finally {
                    runCatching { socket?.close() }
                    if (clientSocket === socket) {
                        clientSocket = null
                    }
                    if (isReceiverConnected) {
                        isReceiverConnected = false
                        connectedReceiverAddress = null
                        if (!isStopping) {
                            updateNotification(getString(R.string.notification_waiting))
                        }
                        publishState()
                    }
                }

                waitBeforeReconnect()
            }
        } finally {
            runCatching { activeAudioRecord?.stop() }
            activeAudioRecord = null
            runCatching { clientSocket?.close() }
            clientSocket = null
            isReceiverConnected = false
            connectedReceiverAddress = null
            isRunning = false
            isFormatSwitching = false
            publishState()
            stopSelf()
        }
    }

    /**
     * Tries the last MYMIC Receiver address first and scans active Wi-Fi IPv4 hosts when that address is unavailable.
     */
    private fun findReceiver(preferredAddress: String?): Socket? {
        val addresses = WifiNetworkAddress.getCandidateAddresses(this)
        if (addresses.isEmpty()) return null

        val preferredCandidate = addresses.firstOrNull {
            it.address.hostAddress == preferredAddress
        }
        if (preferredCandidate != null) {
            connectToReceiver(preferredCandidate)?.let { return it }
        }

        val executor = Executors.newFixedThreadPool(SCAN_CONCURRENCY)
        val completion = ExecutorCompletionService<Socket?>(executor)
        val futures = ArrayList<java.util.concurrent.Future<Socket?>>(addresses.size)

        try {
            addresses.forEach { candidate ->
                if (!isStopping && candidate !== preferredCandidate) {
                    futures += completion.submit(Callable { connectToReceiver(candidate) })
                }
            }

            var completedCount = 0
            while (!isStopping && completedCount < futures.size) {
                val completed = completion.poll(SCAN_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
                    ?: continue
                completedCount++

                val socket = runCatching { completed.get() }.getOrNull()
                if (socket != null) {
                    futures.forEach { future ->
                        if (future !== completed) future.cancel(true)
                    }
                    return socket
                }
            }

            return null
        } finally {
            executor.shutdownNow()
        }
    }

    /**
     * Opens the MYMIC TCP port through the candidate Wi-Fi network and validates the receiver greeting.
     */
    private fun connectToReceiver(candidate: WifiNetworkAddress.CandidateAddress): Socket? {
        val socket = Socket()
        return try {
            candidate.network.bindSocket(socket)
            socket.tcpNoDelay = true
            socket.soTimeout = GREETING_TIMEOUT_MS
            socket.connect(InetSocketAddress(candidate.address, PORT), CONNECT_TIMEOUT_MS)

            val greeting = ByteArray(SERVER_GREETING.size)
            var offset = 0
            val input = socket.getInputStream()
            while (offset < greeting.size) {
                val bytesRead = input.read(greeting, offset, greeting.size - offset)
                if (bytesRead < 0) throw IOException("The receiver closed the discovery connection.")
                offset += bytesRead
            }

            if (!greeting.contentEquals(SERVER_GREETING)) {
                throw IOException("The TCP endpoint is not a MYMIC Receiver.")
            }

            socket.soTimeout = 0
            socket
        } catch (_: Exception) {
            runCatching { socket.close() }
            null
        }
    }

    /**
     * Sends the stable phone identity before the binary microphone stream begins.
     */
    private fun sendClientHello(socket: Socket, channelCount: Int) {
        val preferences = getSharedPreferences(IDENTITY_PREFERENCES_NAME, MODE_PRIVATE)
        val deviceId = preferences.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            preferences.edit().putString(KEY_DEVICE_ID, it).apply()
        }
        val deviceName = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" ")
            .ifBlank { "Android device" }

        val payload = JSONObject()
            .put("magic", CLIENT_HELLO_MAGIC)
            .put("id", deviceId)
            .put("name", deviceName)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val lengthHeader = ByteBuffer.allocate(4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(payload.size)
            .array()

        val output = socket.getOutputStream()
        output.write(lengthHeader)
        output.write(payload)
        output.write(createStreamHeader(channelCount))
        output.flush()
    }

    /**
     * Captures PCM16 audio in the requested channel layout and changes its framing without closing the TCP session.
     */
    private fun streamMicrophone(socket: Socket, initialChannelCount: Int) {
        val output = socket.getOutputStream()
        var streamChannelCount = initialChannelCount

        while (!isStopping && !socket.isClosed) {
            val requestedChannelCount = captureChannelCount
            val audioRecord = try {
                createAndStartAudioRecord(requestedChannelCount)
            } catch (exception: AudioCaptureFormatException) {
                if (!isFormatSwitching || requestedChannelCount == activeChannelCount) {
                    throw exception
                }

                captureChannelCount = activeChannelCount
                isFormatSwitching = false
                channelFormatError = true
                lastError = exception.localizedMessage ?: exception.javaClass.simpleName
                updateNotification(getString(R.string.notification_streaming))
                publishState()
                continue
            }

            activeAudioRecord = audioRecord
            try {
                if (captureChannelCount != requestedChannelCount) {
                    continue
                }

                if (streamChannelCount != requestedChannelCount) {
                    sendFormatFrame(output, requestedChannelCount)
                    streamChannelCount = requestedChannelCount
                }

                activeChannelCount = requestedChannelCount
                isFormatSwitching = false
                channelFormatError = false
                lastError = null
                updateNotification(getString(R.string.notification_streaming))
                publishState()

                val mode = MicChannelMode.fromChannelCount(requestedChannelCount)
                    ?: throw AudioCaptureFormatException(
                        "Unsupported microphone channel count: " + requestedChannelCount,
                    )
                val buffer = ByteArray(
                    AUDIO_FRAMES_PER_BUFFER * mode.channelCount * BYTES_PER_SAMPLE,
                )
                while (!isStopping && !socket.isClosed && captureChannelCount == requestedChannelCount) {
                    val bytesRead = audioRecord.read(
                        buffer,
                        0,
                        buffer.size,
                        AudioRecord.READ_BLOCKING,
                    )
                    if (bytesRead > 0) {
                        if (captureChannelCount != requestedChannelCount) {
                            break
                        }
                        sendAudioFrame(output, buffer, bytesRead)
                    } else if (bytesRead < 0) {
                        if (captureChannelCount != requestedChannelCount) {
                            break
                        }
                        throw IOException("AudioRecord read failed with code: " + bytesRead + ".")
                    }
                }
            } finally {
                if (activeAudioRecord === audioRecord) {
                    activeAudioRecord = null
                }
                if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { audioRecord.stop() }
                }
                audioRecord.release()
            }
        }
    }

    /**
     * Creates and starts a 48 kHz PCM16 AudioRecord with the requested microphone channel layout.
     */
    private fun createAndStartAudioRecord(channelCount: Int): AudioRecord {
        val mode = MicChannelMode.fromChannelCount(channelCount)
            ?: throw AudioCaptureFormatException("Unsupported microphone channel count: " + channelCount)
        val minimumBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            mode.channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minimumBufferSize <= 0) {
            throw AudioCaptureFormatException(
                "AudioRecord does not support 48 kHz " + mode.channelCount + "-channel PCM16 input.",
            )
        }

        val audioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                mode.channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(
                    minimumBufferSize * 2,
                    AUDIO_FRAMES_PER_BUFFER * mode.channelCount * BYTES_PER_SAMPLE,
                ),
            )
        } catch (exception: Exception) {
            throw AudioCaptureFormatException(
                "AudioRecord could not create " + mode.channelCount + "-channel PCM16 input.",
                exception,
            )
        }
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED ||
            audioRecord.channelCount != mode.channelCount ||
            audioRecord.sampleRate != SAMPLE_RATE
        ) {
            audioRecord.release()
            throw AudioCaptureFormatException(
                "AudioRecord could not initialize " + mode.channelCount + "-channel 48 kHz PCM16 input.",
            )
        }

        try {
            audioRecord.startRecording()
        } catch (exception: Exception) {
            audioRecord.release()
            throw AudioCaptureFormatException(
                "AudioRecord could not start " + mode.channelCount + "-channel PCM16 capture.",
                exception,
            )
        }
        if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            audioRecord.release()
            throw AudioCaptureFormatException(
                "AudioRecord did not start " + mode.channelCount + "-channel PCM16 capture.",
            )
        }

        return audioRecord
    }

    /**
     * Sends a channel-layout control frame through the active TCP audio session.
     */
    private fun sendFormatFrame(output: java.io.OutputStream, channelCount: Int) {
        val frameHeader = ByteBuffer.allocate(FRAME_HEADER_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(FRAME_TYPE_FORMAT)
            .putInt(1)
            .array()
        output.write(frameHeader)
        output.write(channelCount)
    }

    /**
     * Sends one framed PCM16 audio block through the active TCP audio session.
     */
    private fun sendAudioFrame(output: java.io.OutputStream, buffer: ByteArray, length: Int) {
        val frameHeader = ByteBuffer.allocate(FRAME_HEADER_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(FRAME_TYPE_AUDIO)
            .putInt(length)
            .array()
        output.write(frameHeader)
        output.write(buffer, 0, length)
    }

    /**
     * Creates the 16-byte MYMIC003 header containing sample rate, initial channel count and PCM bit depth.
     */
    private fun createStreamHeader(channelCount: Int): ByteArray {
        return ByteBuffer.allocate(STREAM_HEADER_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(STREAM_MAGIC)
            .putInt(SAMPLE_RATE)
            .putShort(channelCount.toShort())
            .putShort(BITS_PER_SAMPLE.toShort())
            .array()
    }

    /**
     * Waits before the next receiver discovery attempt after a connection attempt ends.
     */
    private fun waitBeforeReconnect() {
        if (isStopping) return
        try {
            Thread.sleep(RECONNECT_INTERVAL_MS)
        } catch (_: InterruptedException) {
        }
    }

    /**
     * Notifies the visible activity that the foreground-service or receiver connection state changed.
     */
    private fun publishState() {
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
    }

    companion object {
        const val ACTION_START = "badfox.logic.mymic.action.START"
        const val ACTION_UPDATE_CHANNEL_COUNT = "badfox.logic.mymic.action.UPDATE_CHANNEL_COUNT"
        private const val ACTION_STOP = "badfox.logic.mymic.action.STOP"
        const val ACTION_STATE_CHANGED = "badfox.logic.mymic.action.STATE_CHANGED"
        const val EXTRA_CHANNEL_COUNT = "channel_count"

        const val PORT = 47832
        const val SAMPLE_RATE = 48_000
        const val DEFAULT_CHANNEL_COUNT = 1
        const val BITS_PER_SAMPLE = 16
        const val STREAM_HEADER_SIZE = 16
        const val FRAME_HEADER_SIZE = 5
        const val FRAME_TYPE_AUDIO: Byte = 1
        const val FRAME_TYPE_FORMAT: Byte = 2
        const val AUDIO_FRAMES_PER_BUFFER = 4_096
        const val NOTIFICATION_ID = 47832
        const val STOP_PENDING_INTENT_REQUEST = 47833
        const val CHANNEL_ID = "mymic_microphone"

        private const val BYTES_PER_SAMPLE = 2
        private const val SCAN_CONCURRENCY = 32
        private const val CONNECT_TIMEOUT_MS = 350
        private const val GREETING_TIMEOUT_MS = 500
        private const val SCAN_POLL_INTERVAL_MS = 100L
        private const val RECONNECT_INTERVAL_MS = 2_000L
        private const val IDENTITY_PREFERENCES_NAME = "mymic_identity"
        private const val KEY_DEVICE_ID = "device_id"
        private const val CLIENT_HELLO_MAGIC = "MYMIC_HELLO_001"
        private val SERVER_GREETING = "MYMICSV1".toByteArray(Charsets.US_ASCII)

        private class AudioCaptureFormatException(
            message: String,
            cause: Throwable? = null,
        ) : IOException(message, cause)

        val STREAM_MAGIC = "MYMIC003".toByteArray(Charsets.US_ASCII)

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var isReceiverConnected = false
            private set

        @Volatile
        var isFormatSwitching = false
            private set

        @Volatile
        var channelFormatError = false
            private set

        @Volatile
        var activeChannelCount = DEFAULT_CHANNEL_COUNT
            private set

        @Volatile
        var connectedReceiverAddress: String? = null
            private set

        @Volatile
        var lastError: String? = null
            private set
    }
}
