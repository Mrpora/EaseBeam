package io.easebeam.app.compat

import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import io.easebeam.app.codec.CodecPackSession

/**
 * ExoPlayer 外置解码包纯音频渲染器：
 * - 仅在外部 `io.easebeam.codec` 已安装且已信任、支持纯音频软解 ABI，且系统无对应
 *   `MediaCodec` 音频解码器时接管（AC3 / E-AC3 / DTS / TrueHD / Opus / FLAC / MP2 等）；
 * - 视频继续走系统硬解（如 4K50 HEVC 10-bit `OMX.hisi.video.decoder.hevc`），
 *   `:tv` 主 APK 零捆绑 FFmpeg 二进制；
 * - 同时覆盖直播（HLS / MPEG-TS / RTSP）与点播（MKV / MP4 / SMB / DLNA）。
 */
@UnstableApi
class CodecPackAudioRenderer(
    private val appContext: Context,
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink,
) : DecoderAudioRenderer<CodecPackAudioDecoder>(eventHandler, eventListener, audioSink) {

    override fun getName(): String = "CodecPackAudioRenderer"

    override fun supportsFormatInternal(format: Format): Int {
        val mime = format.sampleMimeType ?: return C.FORMAT_UNSUPPORTED_TYPE
        if (codecNameForMime(mime) == null) return C.FORMAT_UNSUPPORTED_TYPE
        val hasSystemDecoder = try {
            MediaCodecUtil.getDecoderInfos(mime, false, false).isNotEmpty()
        } catch (_: Throwable) {
            true
        }
        if (hasSystemDecoder) return C.FORMAT_UNSUPPORTED_SUBTYPE
        if (!canDecode(appContext, format)) return C.FORMAT_UNSUPPORTED_SUBTYPE
        val rawFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(OUT_CHANNELS)
            .setSampleRate(normalizeSampleRate(format.sampleRate))
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .build()
        return if (sinkSupportsFormat(rawFormat)) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE
    }

    override fun createDecoder(
        format: Format,
        cryptoConfig: CryptoConfig?,
    ): CodecPackAudioDecoder {
        val session = CodecPackSession.load(appContext)
            ?: throw CodecPackAudioDecoderException("codec pack unavailable")
        if (!session.supportsAudioDecoder) {
            throw CodecPackAudioDecoderException("codec pack missing audio decoder ABI")
        }
        val codecName = codecNameForMime(format.sampleMimeType)
            ?: throw CodecPackAudioDecoderException("unsupported audio mime: ${format.sampleMimeType}")
        val extra = format.initializationData.firstOrNull()
        Log.i(TAG, "createDecoder mime=${format.sampleMimeType} codec=$codecName rate=${format.sampleRate} ch=${format.channelCount}")
        return CodecPackAudioDecoder(
            session = session,
            codecName = codecName,
            sampleRate = normalizeSampleRate(format.sampleRate),
            channels = format.channelCount.coerceAtLeast(0),
            extradata = extra,
        )
    }

    override fun getOutputFormat(decoder: CodecPackAudioDecoder): Format =
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(decoder.outputChannels)
            .setSampleRate(decoder.outputSampleRate)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .build()

    companion object {
        const val OUT_CHANNELS = 2
        private const val TAG = "CodecPackAudio"
        private const val DEFAULT_SAMPLE_RATE = 48_000

        /** Media3 audio MIME → FFmpeg 解码器短名白名单。 */
        fun codecNameForMime(mimeType: String?): String? {
            val mime = mimeType?.trim()?.lowercase() ?: return null
            return when (mime) {
                MimeTypes.AUDIO_AC3 -> "ac3"
                MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "eac3"
                MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_EXPRESS, "audio/dts",
                MimeTypes.AUDIO_DTS_HD, "audio/vnd.dts.uhd", "audio/vnd.dts.uhd;profile=p2",
                -> "dts"
                MimeTypes.AUDIO_TRUEHD -> "truehd"
                "audio/mlp" -> "mlp"
                MimeTypes.AUDIO_OPUS -> "opus"
                MimeTypes.AUDIO_FLAC -> "flac"
                "audio/mpeg-l1" -> "mp1"
                "audio/mpeg-l2" -> "mp2"
                MimeTypes.AUDIO_ALAC -> "alac"
                MimeTypes.AUDIO_VORBIS -> "vorbis"
                "audio/x-ms-wma" -> "wma"
                "audio/x-ms-wmapro" -> "wmapro"
                "audio/x-ms-wmalossless" -> "wmalossless"
                "audio/ape", "audio/x-ape" -> "ape"
                "audio/x-wavpack", "audio/wavpack" -> "wavpack"
                "audio/x-tta", "audio/tta" -> "tta"
                MimeTypes.AUDIO_AMR_NB -> "amrnb"
                MimeTypes.AUDIO_AMR_WB -> "amrwb"
                else -> null
            }
        }

        fun normalizeSampleRate(sampleRate: Int): Int =
            if (sampleRate in 8_000..192_000) sampleRate else DEFAULT_SAMPLE_RATE

        /** 检查当前是否可由外置解码包软解该音频轨。 */
        fun canDecode(context: Context, format: Format): Boolean {
            if (codecNameForMime(format.sampleMimeType) == null) return false
            val session = CodecPackSession.load(context) ?: return false
            return session.supportsAudioDecoder
        }
    }
}

class CodecPackAudioDecoderException : DecoderException {
    constructor(message: String) : super(message)
    constructor(message: String, cause: Throwable?) : super(message, cause)
}

@UnstableApi
class CodecPackAudioDecoder(
    private val session: CodecPackSession,
    codecName: String,
    sampleRate: Int,
    channels: Int,
    extradata: ByteArray?,
) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, CodecPackAudioDecoderException>(
    @Suppress("UNCHECKED_CAST") (arrayOfNulls<DecoderInputBuffer>(NUM_BUFFERS) as Array<DecoderInputBuffer>),
    @Suppress("UNCHECKED_CAST") (arrayOfNulls<SimpleDecoderOutputBuffer>(NUM_BUFFERS) as Array<SimpleDecoderOutputBuffer>),
) {
    @Volatile
    private var handle: Long = session.audioOpen(codecName, sampleRate, channels, extradata)

    val outputSampleRate: Int
    val outputChannels: Int

    init {
        if (handle == 0L) {
            throw CodecPackAudioDecoderException("audioOpen failed for codec=$codecName")
        }
        val sr = session.audioGetSampleRate(handle)
        val ch = session.audioGetChannels(handle)
        outputSampleRate = if (sr > 0) sr else sampleRate
        outputChannels = if (ch > 0) ch else CodecPackAudioRenderer.OUT_CHANNELS
        setInitialInputBufferSize(INITIAL_INPUT_BUFFER_SIZE)
    }

    override fun getName(): String = "CodecPackAudioDecoder"

    override fun createInputBuffer(): DecoderInputBuffer =
        DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

    override fun createOutputBuffer(): SimpleDecoderOutputBuffer =
        SimpleDecoderOutputBuffer { buffer -> releaseOutputBuffer(buffer) }

    override fun createUnexpectedDecodeException(error: Throwable): CodecPackAudioDecoderException =
        CodecPackAudioDecoderException("unexpected audio decode error", error)

    override fun decode(
        inputBuffer: DecoderInputBuffer,
        outputBuffer: SimpleDecoderOutputBuffer,
        reset: Boolean,
    ): CodecPackAudioDecoderException? {
        val h = handle
        if (h == 0L) return CodecPackAudioDecoderException("decoder closed")
        if (reset) {
            session.audioFlush(h)
        }
        val inBuf = inputBuffer.data ?: return null
        val len = inBuf.remaining()
        if (len <= 0) {
            outputBuffer.addFlag(C.BUFFER_FLAG_DECODE_ONLY)
            return null
        }
        val bytes = ByteArray(len)
        inBuf.get(bytes)
        val pcm = session.audioDecode(h, bytes, 0, len)
            ?: return CodecPackAudioDecoderException("audioDecode failed")
        if (pcm.isEmpty()) {
            outputBuffer.addFlag(C.BUFFER_FLAG_DECODE_ONLY)
            return null
        }
        val out = outputBuffer.init(inputBuffer.timeUs, pcm.size)
        out.put(pcm)
        out.flip()
        return null
    }

    override fun release() {
        super.release()
        val h = handle
        handle = 0L
        if (h != 0L) {
            session.audioClose(h)
        }
    }

    companion object {
        private const val NUM_BUFFERS = 16
        private const val INITIAL_INPUT_BUFFER_SIZE = 16 * 1024
    }
}
