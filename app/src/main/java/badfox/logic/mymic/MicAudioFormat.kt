package badfox.logic.mymic

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * Describes the channel layout used by the MYMIC microphone stream.
 */
enum class MicChannelMode(
    val channelCount: Int,
    val channelMask: Int,
) {
    MONO(1, AudioFormat.CHANNEL_IN_MONO),
    STEREO(2, AudioFormat.CHANNEL_IN_STEREO);

    companion object {
        /**
         * Returns the channel mode corresponding to a stream channel count.
         */
        fun fromChannelCount(channelCount: Int): MicChannelMode? {
            return entries.firstOrNull { it.channelCount == channelCount }
        }
    }
}

/**
 * Checks whether Android can capture the requested 48 kHz PCM16 microphone format.
 */
object MicAudioFormat {
    /**
     * Opens the requested AudioRecord format, captures one short sample and releases the recorder.
     */
    fun isSupported(channelCount: Int): Boolean {
        val mode = MicChannelMode.fromChannelCount(channelCount) ?: return false
        val minimumBufferSize = AudioRecord.getMinBufferSize(
            MicStreamService.SAMPLE_RATE,
            mode.channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minimumBufferSize <= 0) return false

        val audioRecord = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                MicStreamService.SAMPLE_RATE,
                mode.channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(
                    minimumBufferSize * 2,
                    MicStreamService.AUDIO_FRAMES_PER_BUFFER * mode.channelCount * BYTES_PER_SAMPLE,
                ),
            )
        }.getOrNull() ?: return false

        return try {
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED ||
                audioRecord.channelCount != mode.channelCount ||
                audioRecord.sampleRate != MicStreamService.SAMPLE_RATE
            ) {
                return false
            }

            audioRecord.startRecording()
            val sampleBuffer = ShortArray(PROBE_FRAME_COUNT * mode.channelCount)
            val samplesRead = audioRecord.read(
                sampleBuffer,
                0,
                sampleBuffer.size,
                AudioRecord.READ_BLOCKING,
            )
            samplesRead >= mode.channelCount &&
                audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING
        } catch (_: Exception) {
            false
        } finally {
            if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                runCatching { audioRecord.stop() }
            }
            audioRecord.release()
        }
    }

    private const val BYTES_PER_SAMPLE = 2
    private const val PROBE_FRAME_COUNT = 4_096
}
