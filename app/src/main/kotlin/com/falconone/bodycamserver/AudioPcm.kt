package com.falconone.bodycamserver

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TAG = "AudioPcm"

/**
 * Pista de audio de un MP4 → PCM mono a 16 kHz en un fichero temporal, que es lo
 * que come Whisper.
 *
 * A fichero y no a memoria: 20 min de audio en float son ~77 MB, demasiado para
 * el heap de la unidad. En 16 bits son 32 KB/s (~38 MB para 20 min) y se leen
 * por trozos con [PcmFile].
 */
object AudioPcm {

    class NoAudioTrack : Exception("el vídeo no tiene pista de audio")

    /**
     * Decodifica [media] sobre [dest]. Devuelve los segundos de audio escritos.
     * [shouldStop] se consulta entre bloques: grabar manda y el decodificador
     * también suelta la CPU (lanza [InterruptedException]).
     */
    fun decodeToPcm16k(media: File, dest: File, shouldStop: () -> Boolean = { false }): Double {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(media.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw NoAudioTrack()
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)!!

            var inRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            Log.d(TAG, "${media.name}: $mime ${inRate} Hz × $channels")

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }

            var resampler = Resampler(inRate)
            var written = 0L
            BufferedOutputStream(dest.outputStream(), 1 shl 16).use { out ->
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                val scratch = ByteBuffer.allocate(1 shl 16).order(ByteOrder.LITTLE_ENDIAN)

                fun emit(samples: FloatArray, n: Int) {
                    for (i in 0 until n) {
                        val s = (samples[i] * 32767f).toInt().coerceIn(-32768, 32767)
                        if (scratch.remaining() < 2) {
                            out.write(scratch.array(), 0, scratch.position()); scratch.clear()
                        }
                        scratch.putShort(s.toShort())
                    }
                    written += n
                }

                while (!outputDone) {
                    if (shouldStop()) throw InterruptedException("decodificación interrumpida")
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val buf = codec.getInputBuffer(inIdx)!!
                            val size = extractor.readSampleData(buf, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            // El formato real sale aquí: el del contenedor puede mentir
                            // (AAC HE declara la mitad de la frecuencia de salida).
                            val f = codec.outputFormat
                            inRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            resampler = Resampler(inRate)
                            Log.d(TAG, "salida del decodificador: $inRate Hz × $channels")
                        }
                        outIdx >= 0 -> {
                            if (info.size > 0) {
                                val buf = codec.getOutputBuffer(outIdx)!!.order(ByteOrder.LITTLE_ENDIAN)
                                buf.position(info.offset).limit(info.offset + info.size)
                                val shorts = buf.asShortBuffer()
                                val frames = shorts.remaining() / channels
                                val mono = FloatArray(frames)
                                for (i in 0 until frames) {
                                    var acc = 0f
                                    for (c in 0 until channels) acc += shorts.get(i * channels + c)
                                    mono[i] = acc / (channels * 32768f)
                                }
                                resampler.feed(mono, ::emit)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        }
                    }
                }
                resampler.flush(::emit)
                out.write(scratch.array(), 0, scratch.position())
            }
            return written.toDouble() / WhisperNative.SAMPLE_RATE
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    /**
     * A 16 kHz en streaming. Al bajar (lo normal: el AAC sale a 44,1 o 48 kHz) cada
     * muestra de salida es la media de las de entrada que cubre, que hace de filtro
     * antialiasing suficiente para voz; al subir (micros a 8 kHz) interpola lineal.
     */
    private class Resampler(inRate: Int) {
        private val ratio = inRate.toDouble() / WhisperNative.SAMPLE_RATE
        private var buf = FloatArray(1 shl 15)
        private var count = 0
        /** Índice absoluto de entrada de buf[0]. */
        private var base = 0L
        /** Centro, en índice absoluto de entrada, de la próxima muestra de salida. */
        private var next = 0.0
        private val half = if (ratio > 1) ratio / 2 else 0.0
        private val out = FloatArray(4096)
        private var outN = 0

        fun feed(samples: FloatArray, emit: (FloatArray, Int) -> Unit) {
            if (count + samples.size > buf.size) {
                buf = buf.copyOf(maxOf(buf.size * 2, count + samples.size))
            }
            System.arraycopy(samples, 0, buf, count, samples.size)
            count += samples.size
            produce(emit, final = false)
        }

        fun flush(emit: (FloatArray, Int) -> Unit) = produce(emit, final = true)

        private fun produce(emit: (FloatArray, Int) -> Unit, final: Boolean) {
            val end = base + count
            while (true) {
                val need = if (ratio > 1) next + half else next + 1
                if (!final && need >= end) break
                if (final && next >= end) break
                out[outN++] = sample(next, end)
                if (outN == out.size) { emit(out, outN); outN = 0 }
                next += ratio
            }
            if (final && outN > 0) { emit(out, outN); outN = 0 }
            // Descartar lo que ya no va a hacer falta.
            val keepFrom = (kotlin.math.floor(next - half).toLong() - 1).coerceAtLeast(base)
            val drop = (keepFrom - base).toInt()
            if (drop > 0) {
                System.arraycopy(buf, drop, buf, 0, count - drop)
                count -= drop
                base += drop
            }
        }

        private fun at(abs: Long, end: Long): Float =
            if (abs < base || abs >= end) 0f else buf[(abs - base).toInt()]

        private fun sample(center: Double, end: Long): Float {
            if (ratio > 1) {
                val from = kotlin.math.ceil(center - half).toLong()
                val to = kotlin.math.floor(center + half).toLong().coerceAtMost(end - 1)
                var acc = 0f
                var n = 0
                for (i in from..to) { acc += at(i, end); n++ }
                return if (n == 0) 0f else acc / n
            }
            val i = kotlin.math.floor(center).toLong()
            val frac = (center - i).toFloat()
            return at(i, end) * (1 - frac) + at(i + 1, end) * frac
        }
    }
}

/** Lectura por trozos del PCM de 16 bits que deja [AudioPcm.decodeToPcm16k]. */
class PcmFile(private val file: File) : AutoCloseable {
    private val raf = RandomAccessFile(file, "r")
    val samples: Long = file.length() / 2

    fun read(from: Long, n: Int): FloatArray {
        val bytes = ByteArray(n * 2)
        raf.seek(from * 2)
        raf.readFully(bytes)
        val shorts = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return FloatArray(n) { shorts.get(it) / 32768f }
    }

    /**
     * Dónde cortar cerca de [nominalEnd]: el centro del medio segundo más silencioso
     * de los [searchSamples] anteriores. Cortar en mitad de una palabra la pierde en
     * los dos trozos; en una pausa no se pierde nada.
     */
    fun quietestCut(nominalEnd: Long, searchSamples: Int): Long {
        val from = (nominalEnd - searchSamples).coerceAtLeast(0)
        val window = read(from, (nominalEnd - from).toInt())
        val frame = WhisperNative.SAMPLE_RATE / 2
        val step = WhisperNative.SAMPLE_RATE / 10
        var best = nominalEnd
        var bestEnergy = Double.MAX_VALUE
        var start = 0
        while (start + frame <= window.size) {
            var e = 0.0
            for (i in start until start + frame) e += window[i] * window[i]
            if (e < bestEnergy) { bestEnergy = e; best = from + start + frame / 2 }
            start += step
        }
        return best
    }

    override fun close() = raf.close()
}
