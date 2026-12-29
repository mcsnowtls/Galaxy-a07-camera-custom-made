package com.helioraw.camera.video

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.util.Log
import android.view.Surface
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

data class EncoderCapabilityReport(
    val encoderName: String,
    val mime: String,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxBitrateMbps: Int,
    val supportsMain10: Boolean
)

class VideoEncoder(
    private val profile: VideoProfile,
    private val hlg10Enabled: Boolean,
    private val outputFd: FileDescriptor,
    private val orientationHint: Int
) {
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null

    private var videoTrack = -1
    private var audioTrack = -1
    private var muxerStarted = false
    private val muxerLock = Object()
    private val running = AtomicBoolean(false)

    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    var inputSurface: Surface? = null
        private set

    fun start() {
        val mime = profile.codec.mime
        val format = MediaFormat.createVideoFormat(mime, profile.size.width, profile.size.height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            // Max Mode requests a high ceiling; the selected hardware encoder clamps it below.
            setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps)
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, profile.iFrameIntervalSec)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                if (profile.useCbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )

            if (hlg10Enabled && profile.codec == VideoCodecChoice.HEVC) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            } else if (profile.codec == VideoCodecChoice.HEVC) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            } else {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            }
            setInteger(MediaFormat.KEY_COMPLEXITY, 100)
        }

        val encoder = MediaCodec.createEncoderByType(mime)
        val vCaps = try { encoder.codecInfo.getCapabilitiesForType(mime).videoCapabilities } catch (_: Throwable) { null }
        if (vCaps != null) {
            val maxBitrate = vCaps.bitrateRange.upper
            val requestedBitrate = profile.bitrateMbps * 1_000_000
            format.setInteger(MediaFormat.KEY_BIT_RATE, requestedBitrate.coerceIn(vCaps.bitrateRange.lower, maxBitrate))
        }
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (_: Throwable) {
            format.setInteger(MediaFormat.KEY_COMPLEXITY, 50)
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        inputSurface = encoder.createInputSurface()
        encoder.start()
        videoCodec = encoder

        setupAudio()

        muxer = MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
            setOrientationHint(orientationHint)
        }

        running.set(true)
        videoThread = Thread({ drainVideo() }, "HelioRaw-VideoDrain").apply { start() }
        audioThread = if (audioCodec != null && audioRecord != null) {
            Thread({ recordAndDrainAudio() }, "HelioRaw-AudioDrain").apply { start() }
        } else null
    }

    @SuppressLint("MissingPermission")
    private fun setupAudio() {
        try {
            val sampleRate = 48_000
            val channelCfg = AudioFormat.CHANNEL_IN_MONO
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelCfg, AudioFormat.ENCODING_PCM_16BIT)
            val ar = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                channelCfg,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, 16384)
            )
            if (ar.state != AudioRecord.STATE_INITIALIZED) {
                ar.release()
                return
            }
            val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val ac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            ac.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            ac.start()
            ar.startRecording()
            audioRecord = ar
            audioCodec = ac
        } catch (t: Throwable) {
            Log.w("VideoEncoder", "Audio disabled: ${t.message}")
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try { videoCodec?.signalEndOfInputStream() } catch (_: Throwable) {}

        videoThread?.join(4000)
        audioThread?.join(2000)

        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Throwable) {}
        try { audioCodec?.stop(); audioCodec?.release() } catch (_: Throwable) {}
        try { videoCodec?.stop(); videoCodec?.release() } catch (_: Throwable) {}
        try { inputSurface?.release() } catch (_: Throwable) {}
        try {
            synchronized(muxerLock) {
                if (muxerStarted) muxer?.stop()
                muxer?.release()
            }
        } catch (_: Throwable) {}

        videoCodec = null
        audioCodec = null
        audioRecord = null
        inputSurface = null
        muxer = null
        muxerStarted = false
    }

    private fun startMuxerIfReady() {
        synchronized(muxerLock) {
            val audioExpected = audioCodec != null
            if (!muxerStarted && videoTrack >= 0 && (!audioExpected || audioTrack >= 0)) {
                muxer?.start()
                muxerStarted = true
                muxerLock.notifyAll()
            }
        }
    }

    private fun drainVideo() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        var eosSent = false
        while (!eosSent) {
            val idx = codec.dequeueOutputBuffer(info, 10_000)
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        videoTrack = muxer?.addTrack(codec.outputFormat) ?: -1
                    }
                    startMuxerIfReady()
                }
                idx >= 0 -> {
                    val outBuf = codec.getOutputBuffer(idx)
                    if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            while (!muxerStarted && running.get()) muxerLock.wait(50)
                            if (muxerStarted && videoTrack >= 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer?.writeSampleData(videoTrack, outBuf, info)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eosSent = true
                }
                !running.get() && idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    eosSent = true
                }
            }
        }
    }

    private fun recordAndDrainAudio() {
        val ar = audioRecord ?: return
        val ac = audioCodec ?: return
        val pcm = ByteArray(4096)
        val info = MediaCodec.BufferInfo()
        val startNs = System.nanoTime()

        while (running.get()) {
            val read = ar.read(pcm, 0, pcm.size)
            if (read > 0) {
                val inIdx = ac.dequeueInputBuffer(5_000)
                if (inIdx >= 0) {
                    val inBuf: ByteBuffer? = ac.getInputBuffer(inIdx)
                    inBuf?.clear()
                    inBuf?.put(pcm, 0, read)
                    val ptsUs = (System.nanoTime() - startNs) / 1000L
                    ac.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                }
            }
            drainAudioOnce(ac, info)
        }
        val endIdx = ac.dequeueInputBuffer(5_000)
        if (endIdx >= 0) {
            ac.queueInputBuffer(endIdx, 0, 0, (System.nanoTime() - startNs) / 1000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        drainAudioOnce(ac, info)
    }

    private fun drainAudioOnce(ac: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val outIdx = ac.dequeueOutputBuffer(info, 0)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        audioTrack = muxer?.addTrack(ac.outputFormat) ?: -1
                    }
                    startMuxerIfReady()
                }
                outIdx >= 0 -> {
                    val outBuf = ac.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && audioTrack >= 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                muxer?.writeSampleData(audioTrack, outBuf, info)
                            }
                        }
                    }
                    ac.releaseOutputBuffer(outIdx, false)
                }
                else -> break
            }
        }
    }

    companion object {
        fun queryHardwareEncoders(): List<EncoderCapabilityReport> {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val out = mutableListOf<EncoderCapabilityReport>()
            for (info in list) {
                if (!info.isEncoder) continue
                for (mime in info.supportedTypes) {
                    if (mime != MediaFormat.MIMETYPE_VIDEO_HEVC && mime != MediaFormat.MIMETYPE_VIDEO_AVC) continue
                    val caps = info.getCapabilitiesForType(mime)
                    val vc = caps.videoCapabilities ?: continue
                    val hasMain10 = mime == MediaFormat.MIMETYPE_VIDEO_HEVC &&
                        caps.profileLevels.any {
                            it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                        }
                    out += EncoderCapabilityReport(
                        encoderName = info.name,
                        mime = mime,
                        maxWidth = vc.supportedWidths.upper,
                        maxHeight = vc.supportedHeights.upper,
                        maxBitrateMbps = vc.bitrateRange.upper / 1_000_000,
                        supportsMain10 = hasMain10
                    )
                }
            }
            return out
        }
    }
}
