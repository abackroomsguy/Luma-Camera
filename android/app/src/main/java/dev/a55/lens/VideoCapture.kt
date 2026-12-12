package dev.a55.lens

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size

internal data class VideoOptions(
    val resolution: Int = 1080,
    val fps: Int = 30,
    val sound: Boolean = true,
    val zebra: Int = 0,
    val falseColor: Boolean = false,
    val horizon: Boolean = false,
    val landscape: Boolean = false,
    val shutterDenominator: Int = 250
)

internal class VideoCapture private constructor(
    private val context: Context,
    private val uri: Uri,
    private val descriptor: ParcelFileDescriptor,
    val recorder: MediaRecorder,
    val size: Size
) {
    fun finish(): Uri? {
        val playable = runCatching { recorder.stop() }.isSuccess
        dispose()
        if (!playable) {
            context.contentResolver.delete(uri,null,null)
            return null
        }
        val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING,0) }
        return try {
            check(context.contentResolver.update(uri,published,null,null)==1)
            uri
        } catch (e: Exception) {
            context.contentResolver.delete(uri,null,null)
            throw e
        }
    }

    fun abort() {
        dispose()
        context.contentResolver.delete(uri,null,null)
    }

    private fun dispose() {
        runCatching { recorder.release() }
        descriptor.close()
    }

    companion object {
        private fun supports(size: Size, fps: Int): Boolean =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                codec.isEncoder && codec.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC,true) } &&
                    runCatching {
                        val caps = codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in caps.colorFormats &&
                            caps.videoCapabilities.areSizeAndRateSupported(size.width,size.height,fps.toDouble())
                    }.getOrDefault(false)
            }

        fun create(context: Context, options: VideoOptions, portrait: Boolean): VideoCapture {
            val short = options.resolution.coerceIn(720,1080)
            val long = if (short==1080) 1920 else 1280
            val size = if (portrait) Size(short,long) else Size(long,short)
            check(supports(size,options.fps)) { "This device cannot encode ${size.width}×${size.height} at ${options.fps} fps" }
            val taken = System.currentTimeMillis()
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME,"Lens-$taken.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE,"video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH,"DCIM/A55 Lens")
                put(MediaStore.Video.VideoColumns.DATE_TAKEN,taken)
                put(MediaStore.MediaColumns.IS_PENDING,1)
            }
            val media = context.contentResolver
            val uri = requireNotNull(media.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),values))
            var descriptor: ParcelFileDescriptor? = null
            var recorder: MediaRecorder? = null
            try {
                descriptor = requireNotNull(media.openFileDescriptor(uri,"rw"))
                recorder = MediaRecorder(context)
                if (options.sound) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                recorder.setVideoSize(size.width,size.height)
                recorder.setVideoFrameRate(options.fps)
                recorder.setVideoEncodingBitRate(if (short==1080) 16_000_000 else 8_000_000)
                if (options.sound) {
                    recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    recorder.setAudioChannels(1)
                    recorder.setAudioSamplingRate(48_000)
                    recorder.setAudioEncodingBitRate(128_000)
                }
                recorder.setOutputFile(descriptor.fileDescriptor)
                recorder.prepare()
                return VideoCapture(context,uri,descriptor,recorder,size)
            } catch (e: Exception) {
                recorder?.release()
                descriptor?.close()
                media.delete(uri,null,null)
                throw e
            }
        }
    }
}
