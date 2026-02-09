package com.example.music.core

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Collections
import kotlin.math.min

class VocalSeparator(private val context: Context) {
    
    // MDX-Net Parameters for UVR-MDX-NET-Inst_HQ_3
    private val N_FFT = 6144
    private val HOP_LENGTH = 1024
    private val DIM_F = 3072 
    
    private val MODEL_URL = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/UVR-MDX-NET-Inst_HQ_3.onnx"
    private val MODEL_FILENAME = "UVR-MDX-NET-Inst_HQ_3.onnx"

    suspend fun separate(inputFile: File, outputDir: File): File? = withContext(Dispatchers.IO) {
        val modelFile = File(context.filesDir, MODEL_FILENAME)
        if (!modelFile.exists()) {
             downloadModel(modelFile)
        }

        // 1. Decode to Temp File (Raw PCM 16-bit Stereo)
        // Helps avoid OOM by not loading the whole song into memory.
        val tempInput = File(context.cacheDir, "temp_decode_${System.currentTimeMillis()}.raw")
        val (sampleCount, sampleRate) = decodeAudioToTempFile(inputFile, tempInput)
        
        if (sampleCount <= 0) {
            if (tempInput.exists()) tempInput.delete()
            return@withContext null
        }

        val outputFile = File(outputDir, inputFile.nameWithoutExtension + "_instrumental.wav")
        // Prepare Output WAV (RandomAccessFile for header updates)
        // We write directly to the final WAV file to avoid another temporary file.
        val outputRaf = RandomAccessFile(outputFile, "rw")
        
        // Resources to close
        var inputRaf: RandomAccessFile? = null
        var session: OrtSession? = null
        var env: OrtEnvironment? = null
        
        try {
            outputRaf.setLength(0)
            // Write Placeholder Header
            writeWavHeader(outputRaf, sampleRate, 2, 0)
            
            // 2. Prepare Inference buffers
            val processor = AudioProcessor(N_FFT, HOP_LENGTH)
            val window = processor.getWindow()
            
            env = OrtEnvironment.getEnvironment()
            
            // Optimization: Enable NNAPI for Snapdragon 870 (NPU/DSP)
            val options = OrtSession.SessionOptions()
            try {
                // NNAPI is generally best for Qualcomm Hexagon DSP
                options.addNnapi() 
            } catch (e: Exception) {
                e.printStackTrace()
            }
            
            session = try {
                env.createSession(modelFile.absolutePath, options)
            } catch (e: Exception) {
                e.printStackTrace()
                // Fallback to CPU if NNAPI fails
                env.createSession(modelFile.absolutePath, OrtSession.SessionOptions())
            }
            
            // Optimization: Increase chunk size slightly if memory allows, but 256 frames is standard for MDX
            // 256 frames * 1024 hop = ~262k samples.
            // Onnx Runtime overhead is per call. 256 is decent.
            // Let's stick to 256 for stability but ensure I/O is buffered.
            val CHUNK_SIZE = 256
            val numFrames = ((sampleCount - N_FFT) / HOP_LENGTH + 1).toInt()
            
            inputRaf = RandomAccessFile(tempInput, "r")
            
            // Input Buffer for ONNX (Flattened: 4 * DIM_F * CHUNK_SIZE)
            val inputValues = FloatArray(4 * DIM_F * CHUNK_SIZE)
            
            // Overlap-Add Buffers (Persistent between chunks)
            // Storing tails from previous chunk to add to the next
            val overlapL = FloatArray(N_FFT)
            val overlapR = FloatArray(N_FFT)
            val overlapW = FloatArray(N_FFT)
            
            var samplesWritten = 0L
            
            // Optimization: Reuse ByteBuffers
            // Max bytes per chunk read = (256*1024 + 6144) * 4 bytes ≈ 1.1MB
            val maxReadBytes = ((CHUNK_SIZE * HOP_LENGTH) + N_FFT) * 4
            val readBufferBytes = ByteArray(maxReadBytes)
            
            // Optimization: Write buffer
            val writeBufferBytes = ByteBuffer.allocate(CHUNK_SIZE * HOP_LENGTH * 4).order(ByteOrder.LITTLE_ENDIAN)
            
            // 3. Main Streaming Loop
            for (chunkStartFrame in 0 until numFrames step CHUNK_SIZE) {
                val validFramesInChunk = min(CHUNK_SIZE, numFrames - chunkStartFrame)
                
                // --- Input Reading ---
                val startSampleUser = chunkStartFrame.toLong() * HOP_LENGTH
                // We need enough samples to cover the last frame's window
                val requiredSamples = (validFramesInChunk - 1) * HOP_LENGTH + N_FFT
                
                // Read from temp raw file
                inputRaf.seek(startSampleUser * 4L) // 4 bytes = 2 channels * 2 bytes (16-bit)
                val bufferSize = requiredSamples * 4
                
                // Read into pre-allocated buffer
                inputRaf.read(readBufferBytes, 0, bufferSize)
                
                // Convert to Float Arrays for Processing
                val chunkInL = FloatArray(requiredSamples)
                val chunkInR = FloatArray(requiredSamples)
                val bb = ByteBuffer.wrap(readBufferBytes, 0, bufferSize).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                
                // Optimization: Unrolled loop or unsafe? fast access
                // ShortBuffer.get() is relatively fast.
                for (i in 0 until requiredSamples) {
                    if (bb.hasRemaining()) {
                        val s = bb.get()
                        chunkInL[i] = s / 32768f
                        if (bb.hasRemaining()) {
                            chunkInR[i] = bb.get() / 32768f
                        } else {
                            chunkInR[i] = s / 32768f 
                        }
                    }
                }
                
                // --- Prepare STFT Batch ---
                inputValues.fill(0f)
                val offsetCh1 = DIM_F * CHUNK_SIZE
                val offsetCh2 = 2 * DIM_F * CHUNK_SIZE
                val offsetCh3 = 3 * DIM_F * CHUNK_SIZE
                
                for (t in 0 until validFramesInChunk) {
                    val sampleOffset = t * HOP_LENGTH
                    
                    val lFrame = FloatArray(N_FFT)
                    val rFrame = FloatArray(N_FFT)
                    System.arraycopy(chunkInL, sampleOffset, lFrame, 0, min(N_FFT, requiredSamples - sampleOffset))
                    System.arraycopy(chunkInR, sampleOffset, rFrame, 0, min(N_FFT, requiredSamples - sampleOffset))
                    
                    val lSpec = processor.stftFrame(lFrame)
                    val rSpec = processor.stftFrame(rFrame)
                    
                    // Transpose
                    for (f in 0 until DIM_F) {
                        val idx = f * CHUNK_SIZE + t
                        inputValues[idx] = lSpec[2 * f]
                        inputValues[offsetCh1 + idx] = lSpec[2 * f + 1]
                        inputValues[offsetCh2 + idx] = rSpec[2 * f]
                        inputValues[offsetCh3 + idx] = rSpec[2 * f + 1]
                    }
                }
                
                // --- Inference ---
                val inputBuffer = FloatBuffer.wrap(inputValues)
                val shape = longArrayOf(1, 4, DIM_F.toLong(), CHUNK_SIZE.toLong())
                val tensor = OnnxTensor.createTensor(env, inputBuffer, shape)
                
                val result = session.run(Collections.singletonMap("input", tensor))
                val outputTensor = result[0] as OnnxTensor
                val outputBuffer = outputTensor.floatBuffer
                
                // --- ISTFT & Overlap Add ---
                val chunkOutL = FloatArray(requiredSamples)
                val chunkOutR = FloatArray(requiredSamples)
                val chunkOutW = FloatArray(requiredSamples)
                
                // Pre-fill with overlap
                System.arraycopy(overlapL, 0, chunkOutL, 0, N_FFT)
                System.arraycopy(overlapR, 0, chunkOutR, 0, N_FFT)
                System.arraycopy(overlapW, 0, chunkOutW, 0, N_FFT)

                overlapL.fill(0f)
                overlapR.fill(0f)
                overlapW.fill(0f)
                
                for (t in 0 until validFramesInChunk) {
                    val lSpecRecon = FloatArray(N_FFT * 2)
                    val rSpecRecon = FloatArray(N_FFT * 2)
                    
                    for (f in 0 until DIM_F) {
                        val idx = f * CHUNK_SIZE + t
                        lSpecRecon[2*f] = outputBuffer.get(idx)
                        lSpecRecon[2*f+1] = outputBuffer.get(offsetCh1 + idx)
                        rSpecRecon[2*f] = outputBuffer.get(offsetCh2 + idx)
                        rSpecRecon[2*f+1] = outputBuffer.get(offsetCh3 + idx)
                    }
                    
                    val lPcm = processor.istftFrame(lSpecRecon)
                    val rPcm = processor.istftFrame(rSpecRecon)
                    
                    val sampleOffset = t * HOP_LENGTH
                    for (j in 0 until N_FFT) {
                        if (sampleOffset + j < requiredSamples) {
                            chunkOutL[sampleOffset + j] += lPcm[j]
                            chunkOutR[sampleOffset + j] += rPcm[j]
                            chunkOutW[sampleOffset + j] += window[j] * window[j]
                        }
                    }
                }
                
                result.close()
                tensor.close()
                outputTensor.close()
                
                // --- Write Output ---
                val safeLength = validFramesInChunk * HOP_LENGTH
                writeBufferBytes.clear()
                // Use a smaller accumulation loop to avoid huge object created? No, allocate once.
                
                for (i in 0 until safeLength) {
                    val w = chunkOutW[i]
                    if (w > 1e-6) {
                        chunkOutL[i] /= w
                        chunkOutR[i] /= w
                    }
                    val lShort = (chunkOutL[i] * 32767).toInt().coerceIn(-32768, 32767).toShort()
                    val rShort = (chunkOutR[i] * 32767).toInt().coerceIn(-32768, 32767).toShort()
                    writeBufferBytes.putShort(lShort)
                    writeBufferBytes.putShort(rShort)
                }
                outputRaf.write(writeBufferBytes.array(), 0, safeLength * 4)
                samplesWritten += safeLength
                
                // Save tail
                val tailLength = requiredSamples - safeLength
                System.arraycopy(chunkOutL, safeLength, overlapL, 0, tailLength)
                System.arraycopy(chunkOutR, safeLength, overlapR, 0, tailLength)
                System.arraycopy(chunkOutW, safeLength, overlapW, 0, tailLength)
            }
            
            // --- Final Flush ---
            val outBytes = ByteBuffer.allocate(N_FFT * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until N_FFT) {
                val w = overlapW[i]
                if (w > 1e-6) {
                    overlapL[i] /= w
                    overlapR[i] /= w
                }
                val lShort = (overlapL[i] * 32767).toInt().coerceIn(-32768, 32767).toShort()
                val rShort = (overlapR[i] * 32767).toInt().coerceIn(-32768, 32767).toShort()
                outBytes.putShort(lShort)
                outBytes.putShort(rShort)
            }
            outputRaf.write(outBytes.array())
            samplesWritten += N_FFT
            
            // Fix Header
            writeWavHeader(outputRaf, sampleRate, 2, samplesWritten)
             // Close RAF so file is flushed before tagging
            outputRaf.close() 

            // 4. Copy Metadata (Tags + Cover)
            try {
                if (inputFile.exists() && outputFile.exists()) {
                     val tagger = MusicTagger()
                     tagger.copyTags(inputFile, outputFile)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
            
        } catch (e: Exception) {
            e.printStackTrace()
            return@withContext null
        } finally {
            inputRaf?.close()
             // outputRaf closed above for tagging
            if (outputRaf.channel.isOpen) outputRaf.close()
            session?.close()
            if (tempInput.exists()) tempInput.delete()
        }

        return@withContext outputFile
    }

    private fun decodeAudioToTempFile(inputFile: File, tempFile: File): Pair<Long, Int> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(inputFile.absolutePath)
        } catch (e: Exception) {
            e.printStackTrace()
            return Pair(0L, 44100)
        }

        val trackIndex = 0
        extractor.selectTrack(trackIndex)
        val format = extractor.getTrackFormat(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: "audio/raw"
        val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
        val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
        
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()
        
        val info = MediaCodec.BufferInfo()
        var isEOS = false
        var totalSamples = 0L
        
        val fos = FileOutputStream(tempFile)
        // Optimization: Increase Buffer Size for File Output (512KB)
        val bos = BufferedOutputStream(fos, 512 * 1024)
        
        try {
            while (true) {
                if (!isEOS) {
                    val inIndex = codec.dequeueInputBuffer(2000)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex)
                        val sampleSize = extractor.readSampleData(buffer!!, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            isEOS = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                
                val outIndex = codec.dequeueOutputBuffer(info, 2000)
                if (outIndex >= 0) {
                    val outBuffer = codec.getOutputBuffer(outIndex)
                    val chunk = ByteArray(info.size)
                    outBuffer?.get(chunk)
                    outBuffer?.clear()
                    
                    if (channels == 2) {
                        bos.write(chunk)
                        totalSamples += chunk.size / 4
                    } else {
                        val shorts = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val stereoBytes = ByteArray(shorts.remaining() * 4)
                        val stereoBuf = ByteBuffer.wrap(stereoBytes).order(ByteOrder.LITTLE_ENDIAN)
                        
                        while (shorts.hasRemaining()) {
                            val s = shorts.get()
                            stereoBuf.putShort(s)
                            stereoBuf.putShort(s)
                            totalSamples++
                        }
                        bos.write(stereoBytes)
                    }
                    
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            try {
                codec.stop()
                codec.release()
                extractor.release()
                bos.close()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return Pair(totalSamples, sampleRate)
    }

    private fun writeWavHeader(raf: RandomAccessFile, sampleRate: Int, channels: Int, totalSamples: Long) {
        val totalDataLen = totalSamples * channels * 2
        val totalLength = totalDataLen + 36
        val byteRate = sampleRate * channels * 16 / 8

        raf.seek(0)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(totalLength.toInt())
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16) // Subchunk1Size
        header.putShort(1) // AudioFormat 1=PCM
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort((channels * 2).toShort()) // BlockAlign
        header.putShort(16) // BitsPerSample
        header.put("data".toByteArray())
        header.putInt(totalDataLen.toInt())
        raf.write(header.array())
        
        if (totalSamples == 0L) {
             raf.seek(44)
        }
    }
    
    private fun downloadModel(target: File) {
        val client = okhttp3.OkHttpClient()
        val req = okhttp3.Request.Builder().url(MODEL_URL).build()
        client.newCall(req).execute().use { resp ->
            if (resp.isSuccessful) {
                target.outputStream().use { os -> resp.body?.byteStream()?.copyTo(os) }
            }
        }
    }
}
