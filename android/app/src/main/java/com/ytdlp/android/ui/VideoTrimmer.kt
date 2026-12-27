package com.ytdlp.android.ui

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale

/**
 * 实况合成用的视频裁剪（v2.2.2）。
 *
 * 为什么不用 ffmpeg 重新编码：Android 端为控制体积与许可证只编了 LGPL 组件，
 * 没有 libx264 之类的 H.264 编码器（`--disable-gpl`），`-c copy` 又只能切在关键帧上，
 * 对 2~3 秒的实况片段等于没裁。
 *
 * 所以主路线走系统能力：**MediaCodec 解码 → 编码器输入 Surface → 重新编码 H.264**，
 * 音轨用 MediaExtractor 原样搬运（AAC 等无需重编码），最后交给 MediaMuxer 封装成 mp4。
 * 这是帧级精确的（区间外的帧直接不渲染进编码器），所有 Android 8.0+ 设备都自带 H.264 编码器。
 *
 * 极少数机型编码器异常时，退回 ffmpeg 流复制（`-c copy`，关键帧精度），保证功能可用；
 * 两条路都失败才抛错给界面。
 */
object VideoTrimmer {

    private const val TIMEOUT_US = 10_000L

    /**
     * 把 [src] 的 [startMs, endMs) 区间裁剪到 [dst]。
     *
     * @throws IllegalStateException 裁剪失败（文件不存在、区间无效、编码器不可用等）
     */
    fun trim(src: File, dst: File, startMs: Long, endMs: Long, ffmpegPath: String? = null): File {
        require(src.isFile) { "原视频不在了" }
        val start = startMs.coerceAtLeast(0L)
        if (endMs <= start + 100) throw IllegalArgumentException("裁剪区间太短，至少保留 0.1 秒")
        dst.parentFile?.mkdirs()
        if (dst.exists()) dst.delete()

        val primaryErr = runCatching { transcode(src, dst, start, endMs) }.exceptionOrNull()
        if (primaryErr == null && validTrim(dst, start, endMs)) return dst

        // 退回 ffmpeg 流复制（关键帧精度，但至少不会把功能卡死）
        runCatching { dst.delete() }
        if (!ffmpegPath.isNullOrBlank() && File(ffmpegPath).isFile) {
            val fallback = runCatching { ffmpegCopyTrim(File(ffmpegPath), src, dst, start, endMs) }
            if (fallback.isSuccess && dst.isFile && dst.length() > 0) return dst
            throw IllegalStateException(
                "裁剪失败：${primaryErr?.message ?: "编码器输出异常"}；" +
                    "备用方案也失败：${fallback.exceptionOrNull()?.message ?: "未知错误"}"
            )
        }
        throw IllegalStateException("裁剪失败：${primaryErr?.message ?: "编码器输出异常"}")
    }

    private fun validTrim(dst: File, startMs: Long, endMs: Long): Boolean {
        if (!dst.isFile || dst.length() <= 0) return false
        val dur = runCatching {
            MediaMetadataRetriever().use { mmr ->
                mmr.setDataSource(dst.absolutePath)
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
            }
        }.getOrDefault(0L)
        if (dur <= 0) return false
        return kotlin.math.abs(dur - (endMs - startMs)) <= 900
    }

    private fun transcode(src: File, dst: File, startMs: Long, endMs: Long) {
        val startUs = startMs * 1000
        val endUs = endMs * 1000
        val extractor = MediaExtractor()
        extractor.setDataSource(src.absolutePath)

        var videoTrack = -1
        var audioTrack = -1
        var videoFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
            if (videoTrack < 0 && mime.startsWith("video/")) {
                videoTrack = i
                videoFormat = f
            } else if (audioTrack < 0 && mime.startsWith("audio/")) {
                audioTrack = i
            }
        }
        if (videoTrack < 0 || videoFormat == null) {
            extractor.release()
            throw IllegalStateException("视频里没有视频轨")
        }

        // ---- 音轨：按时间区间原样搬运采样（AAC 一帧约 21ms，边界误差可忽略）----
        var audioFormat: MediaFormat? = null
        val audioSamples = ArrayList<Pair<ByteArray, Pair<Long, Int>>>()
        if (audioTrack >= 0) {
            val aEx = MediaExtractor()
            try {
                aEx.setDataSource(src.absolutePath)
                aEx.selectTrack(audioTrack)
                val af = aEx.getTrackFormat(audioTrack)
                val mime = af.getString(MediaFormat.KEY_MIME).orEmpty()
                val maxInput = runCatching { af.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }
                    .getOrDefault(0)
                val cap = if (maxInput in 1..(4 * 1024 * 1024)) maxInput else 256 * 1024
                if (mime.startsWith("audio/")) {
                    audioFormat = af
                    aEx.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    var guard = 0
                    while (guard++ < 200_000) {
                        val pts = aEx.sampleTime
                        if (pts < 0 || pts >= endUs) break
                        val buf = ByteBuffer.allocate(cap)
                        val n = aEx.readSampleData(buf, 0)
                        if (n < 0) break
                        if (pts >= startUs && n > 0) {
                            val data = ByteArray(n)
                            buf.position(0)
                            buf.limit(n)
                            buf.get(data)
                            audioSamples += data to (pts - startUs to 0)
                        }
                        if (!aEx.advance()) break
                    }
                }
            } catch (_: Exception) {
                audioSamples.clear()
                audioFormat = null
            } finally {
                runCatching { aEx.release() }
            }
        }

        val width = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
        val height = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
        if (width <= 0 || height <= 0) {
            extractor.release()
            throw IllegalStateException("视频尺寸异常")
        }
        val rotation = runCatching { videoFormat.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
        val frameRate = runCatching { videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE) }
            .getOrDefault(30).coerceIn(15, 60)
        val srcBitrate = runCatching { videoFormat.getInteger(MediaFormat.KEY_BIT_RATE) }.getOrDefault(0)
        val bitrate = (if (srcBitrate > 0) srcBitrate else width * height * 4)
            .coerceIn(1_000_000, 16_000_000)

        val encFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC, width, height
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val srcMime = videoFormat.getString(MediaFormat.KEY_MIME)!!
        val decoder = MediaCodec.createDecoderByType(srcMime)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var videoTrackIndex = -1
        var audioTrackIndex = -1
        try {
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            encoder.start()

            decoder.configure(videoFormat, inputSurface, null, 0)
            decoder.start()

            muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotation)
            if (audioFormat != null && audioSamples.isNotEmpty()) {
                audioTrackIndex = muxer.addTrack(audioFormat)
            }

            extractor.selectTrack(videoTrack)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val bufInfo = MediaCodec.BufferInfo()
            var decoderInputDone = false
            var decoderDone = false
            var encoderEosSignaled = false
            var encoderDone = false
            var renderedFrames = 0
            var idleRounds = 0

            fun startMuxerIfReady() {
                if (muxerStarted || videoTrackIndex < 0) return
                muxer!!.start()
                muxerStarted = true
                if (audioTrackIndex >= 0) {
                    for ((data, meta) in audioSamples) {
                        val b = ByteBuffer.wrap(data)
                        val bi = MediaCodec.BufferInfo().apply {
                            set(0, data.size, meta.first, meta.second)
                        }
                        runCatching { muxer!!.writeSampleData(audioTrackIndex, b, bi) }
                    }
                }
            }

            fun drainEncoder(timeoutUs: Long): Boolean {
                while (true) {
                    val idx = encoder.dequeueOutputBuffer(bufInfo, timeoutUs)
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) return false
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        videoTrackIndex = muxer!!.addTrack(encoder.outputFormat)
                        startMuxerIfReady()
                        continue
                    }
                    if (idx < 0) continue
                    if (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        bufInfo.size = 0
                    }
                    if (bufInfo.size > 0 && muxerStarted) {
                        val out = encoder.getOutputBuffer(idx)!!
                        out.position(bufInfo.offset)
                        out.limit(bufInfo.offset + bufInfo.size)
                        bufInfo.presentationTimeUs =
                            (bufInfo.presentationTimeUs - startUs).coerceAtLeast(0L)
                        muxer!!.writeSampleData(videoTrackIndex, out, bufInfo)
                    }
                    val eos = bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    encoder.releaseOutputBuffer(idx, false)
                    if (eos) return true
                }
            }

            while (!encoderDone) {
                if (!decoderInputDone) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        val pts = extractor.sampleTime
                        if (size < 0 || pts < 0 || pts >= endUs) {
                            decoder.queueInputBuffer(
                                inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            decoderInputDone = true
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, pts, 0)
                            runCatching { extractor.advance() }
                        }
                    }
                }

                // 解码输出：区间内的帧渲染进编码器 Surface，区间外的直接丢弃
                var progressed = false
                while (true) {
                    val outIdx = decoder.dequeueOutputBuffer(bufInfo, 0)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (outIdx < 0) continue
                    progressed = true
                    val config = bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val eos = bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val pts = bufInfo.presentationTimeUs
                    val render = !config && !eos && pts >= startUs && pts < endUs
                    decoder.releaseOutputBuffer(outIdx, render)
                    if (render) renderedFrames++
                    if (eos) {
                        decoderDone = true
                        break
                    }
                }

                if (decoderDone && !encoderEosSignaled) {
                    // 让编码器把剩余帧刷完并收到 EOS
                    encoder.signalEndOfInputStream()
                    encoderEosSignaled = true
                }
                if (drainEncoder(if (decoderDone) TIMEOUT_US else 0L)) encoderDone = true

                if (decoderDone && encoderEosSignaled && renderedFrames == 0) {
                    throw IllegalStateException("选中的区间里没有可渲染的画面")
                }
                if (!progressed && decoderDone && encoderEosSignaled) {
                    if (++idleRounds > 500) throw IllegalStateException("编码器没有响应")
                }
            }

            if (renderedFrames <= 0) throw IllegalStateException("选中的区间里没有可渲染的画面")
            if (muxerStarted) muxer!!.stop()
        } finally {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
            runCatching { extractor.release() }
            if (muxer != null) runCatching { muxer!!.release() }
        }
    }

    /** 备用路线：ffmpeg 流复制裁剪（只切在关键帧，精度不如主路线，但不重编码）。 */
    private fun ffmpegCopyTrim(ffmpeg: File, src: File, dst: File, startMs: Long, endMs: Long) {
        val cmd = listOf(
            ffmpeg.absolutePath,
            "-y", "-hide_banner", "-loglevel", "error",
            "-ss", String.format(Locale.US, "%.3f", startMs / 1000.0),
            "-i", src.absolutePath,
            "-t", String.format(Locale.US, "%.3f", (endMs - startMs) / 1000.0),
            "-c", "copy", "-avoid_negative_ts", "make_zero",
            dst.absolutePath,
        )
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        val code = proc.waitFor()
        if (code != 0 || !dst.isFile || dst.length() <= 0) {
            runCatching { dst.delete() }
            throw IllegalStateException(output.takeLast(200).ifBlank { "ffmpeg 退出码 $code" })
        }
    }
}
