package com.example.encryptedstream

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.MulticastSocket
import java.net.InetAddress
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    // ---------------- CONFIGURATION ----------------
    // Must exactly match the Linux sender's config.
    private val MULTICAST_GROUP = "224.1.1.1"
    private val PORT = 5000

    // Same 32-byte AES-256 key as the Python sender. Paste the same hex
    // string you generated for stream_sender.py's AES_KEY here.
    private val AES_KEY_HEX = "c3907d3568852b68a022004df068b9ce854e1ecb3e9d02558bbb2fdf0caf12e0"

    private val PACKET_BUFFER_SIZE = 2048 // header(16) + chunk(1024) + tag(16) + margin

    private lateinit var surfaceView: SurfaceView
    private var decoder: MediaCodec? = null
    private var decoderStarted = false
    private var socket: MulticastSocket? = null
    private var wifiLock: WifiManager.MulticastLock? = null

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.IO + job)

    private val secretKey = SecretKeySpec(hexToBytes(AES_KEY_HEX), "AES")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Minimal layout: just a fullscreen SurfaceView.
        // If you already have activity_main.xml with a SurfaceView, use
        // setContentView(R.layout.activity_main) and findViewById instead.
        surfaceView = SurfaceView(this)
        setContentView(surfaceView)
        surfaceView.holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        // Wait for surfaceChanged (which gives us actual dimensions) before
        // starting the decoder.
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!decoderStarted) {
            startDecoder(holder.surface)
            startUdpReceiver()
            startOutputDrainLoop()
            decoderStarted = true
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopEverything()
    }

    // ---------------- MEDIACODEC SETUP ----------------
    private fun startDecoder(surface: Surface) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
        // Some devices need a max input size hint; safe default.
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)

        decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, surface, null, 0)
            start()
        }
    }

    // ---------------- UDP RECEIVE + DECRYPT LOOP ----------------
    private fun startUdpReceiver() {
        scope.launch {
            try {
                val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                wifiLock = wifi.createMulticastLock("streamLock").apply { acquire() }

                socket = MulticastSocket(PORT).apply {
                    joinGroup(InetAddress.getByName(MULTICAST_GROUP))
                }

                val buffer = ByteArray(PACKET_BUFFER_SIZE)
                var expectedSeq = -1 // Add this to track drops

                while (job.isActive) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket?.receive(packet)

                    // 1. Extract the 4-byte sequence number first
                    val seqBytes = packet.data.copyOfRange(0, 4)
                    val currentSeq = java.nio.ByteBuffer.wrap(seqBytes).int

                    // 2. Check for dropped packets
                    if (expectedSeq != -1 && currentSeq != expectedSeq) {
                        android.util.Log.w("StreamDebug", "UDP DROP DETECTED! Expected $expectedSeq, got $currentSeq. Flushing NAL buffer.")
                        nalBuffer.reset() // Critical: dump the corrupted partial NAL
                        frameAccumulator.reset()
                    }
                    expectedSeq = currentSeq + 1

                    val data = packet.data.copyOfRange(0, packet.length)
                    val decrypted = decryptPacket(data) ?: continue

                    extractAndFeedNals(decrypted)
                }
            } catch (e: Exception) {
                android.util.Log.e("StreamDebug", "Receive loop crashed", e)
            }
        }
    }

    /**
     * Packet layout from the sender (see stream_sender.py):
     *   [4 bytes seq_num][12 bytes nonce][ciphertext + 16-byte GCM tag]
     */
    private fun decryptPacket(packet: ByteArray): ByteArray? {
        if (packet.size < 4 + 12 + 16) return null // too short to be valid

        val nonce = packet.copyOfRange(4, 16)
        val ciphertextWithTag = packet.copyOfRange(16, packet.size)

        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val spec = GCMParameterSpec(128, nonce) // 128-bit auth tag, matches Python default
            cipher.init(Cipher.DECRYPT_MODE, secretKey, spec)
            cipher.doFinal(ciphertextWithTag)
        } catch (e: Exception) {
            // Auth tag mismatch (corrupted/tampered packet) or malformed
            // data -- drop this packet rather than crash.
            null
        }
    }

    // ---------------- NAL UNIT REASSEMBLY ----------------
    // Fixed-size UDP chunks don't align with h264 NAL unit boundaries.
    // MediaCodec requires each input buffer to be one (or more) complete
    // NAL unit(s) starting at a proper 00 00 01 / 00 00 00 01 start code --
    // feeding it arbitrary byte fragments produces garbled/green output.
    // So we accumulate incoming bytes here and only release complete NALs.
    private val nalBuffer = ByteArrayOutputStream()
    private val MAX_NAL_BUFFER_BYTES = 200_000 // ~200KB; a real NAL unit should never get this large

    private fun extractAndFeedNals(newBytes: ByteArray) {
        nalBuffer.write(newBytes)
        val data = nalBuffer.toByteArray()
        val markers = findStartCodeIndices(data)

        if (markers.size < 2) {
            // No usable NAL boundary yet. If the buffer has grown way past
            // what a real NAL unit should be, we likely lost the packet
            // that would've contained the next start code -- drop this
            // corrupted stretch and wait fresh for the next keyframe,
            // instead of silently stalling forever.
            if (data.size > MAX_NAL_BUFFER_BYTES) {
                android.util.Log.w("StreamDebug", "NAL buffer overflow (${data.size} bytes), resetting")
                nalBuffer.reset()
            }
            return
        }

        for (i in 0 until markers.size - 1) {
            val nal = data.copyOfRange(markers[i], markers[i + 1])
            feedToDecoder(nal)
        }

        // Keep the last (possibly incomplete) NAL for the next round.
        val remainder = data.copyOfRange(markers.last(), data.size)
        nalBuffer.reset()
        nalBuffer.write(remainder)
    }

    /** Finds every index where a 00 00 01 start-code prefix begins. */
    private fun findStartCodeIndices(data: ByteArray): List<Int> {
        val indices = mutableListOf<Int>()
        var i = 0
        while (i < data.size - 2) {
            // Looking for 00 00 01
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                // If it's a 4-byte start code (00 00 00 01), capture the first zero
                if (i > 0 && data[i - 1] == 0.toByte()) {
                    indices.add(i - 1)
                } else {
                    indices.add(i)
                }
                i += 3
            } else {
                i++
            }
        }
        return indices
    }

    private var configSent = false
    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null
    private val frameAccumulator = ByteArrayOutputStream()

    private var frameCounter = 0L
    private val frameDurationUs = 1_000_000L / 30

    // ---------------- FEED DECODED H264 BYTES INTO MEDIACODEC ----------------
    private fun feedToDecoder(chunk: ByteArray) {
        if (chunk.size < 4) return

        // Safely locate the NAL Type byte, handling both 3-byte and 4-byte start codes
        var offset = 0
        if (chunk[0] == 0.toByte() && chunk[1] == 0.toByte() && chunk[2] == 0.toByte() && chunk[3] == 1.toByte()) {
            offset = 4
        } else if (chunk[0] == 0.toByte() && chunk[1] == 0.toByte() && chunk[2] == 1.toByte()) {
            offset = 3
        } else {
            return // Malformed chunk, ignore
        }

        val nalType = chunk[offset].toInt() and 0x1F

        // 1. Intercept and cache the config headers
        if (nalType == 7) {
            cachedSps = chunk.copyOf()
            return
        }
        if (nalType == 8) {
            cachedPps = chunk.copyOf()
            return
        }

        // 2. Accumulate picture frames
        frameAccumulator.write(chunk)

        if (nalType == 1 || nalType == 5) {
            val payload = frameAccumulator.toByteArray()
            frameAccumulator.reset()

            val codec = decoder ?: return

            // 3. EXPLICIT HARDWARE INITIALIZATION (Happens exactly once)
            if (!configSent && cachedSps != null && cachedPps != null) {
                val configBuf = ByteArrayOutputStream()
                configBuf.write(cachedSps)
                configBuf.write(cachedPps)
                val configData = configBuf.toByteArray()

                val index = codec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val buffer = codec.getInputBuffer(index) ?: return
                    buffer.clear()
                    buffer.put(configData)
                    // The magic flag that prevents hardware decoders from freezing
                    codec.queueInputBuffer(index, 0, configData.size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                    configSent = true
                    android.util.Log.e("StreamDebug", ">>> SENT HARDWARE CODEC CONFIG <<<")
                }
            }

            // 4. Feed the actual frame data
            if (configSent) {
                val index = codec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val buffer = codec.getInputBuffer(index) ?: return
                    buffer.clear()
                    buffer.put(payload)
                    val ptsUs = frameCounter * frameDurationUs
                    codec.queueInputBuffer(index, 0, payload.size, ptsUs, 0)
                    frameCounter++
                    android.util.Log.d("StreamDebug", "Queued Frame (Type $nalType), Size: ${payload.size}, ptsUs=$ptsUs")
                }
            }
        }
    }

    // ---------------- DEDICATED OUTPUT-DRAIN LOOP ----------------
    // Runs continuously and independently of the input feed, so decoded
    // frames get released to the Surface (and their buffers freed back to
    // the codec) as fast as the decoder produces them -- instead of only
    // being checked once, immediately, right after each input queue call
    // (which mostly finds nothing ready yet and starves the input side).
    private fun startOutputDrainLoop() {
        scope.launch {
            val bufferInfo = MediaCodec.BufferInfo()
            var framesRendered = 0
            var loopSpins = 0 // Heartbeat counter

            android.util.Log.e("StreamDebug", "=== DRAIN LOOP STARTED ===") // TRACER BULLET

            try {
                while (job.isActive) {
                    val codec = decoder ?: break
                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)

                    if (outputIndex >= 0) {
                        codec.releaseOutputBuffer(outputIndex, bufferInfo.presentationTimeUs * 1000L)
                        framesRendered++
                        if (framesRendered % 1 == 0) {
                            android.util.Log.d("StreamDebug", "framesRendered=$framesRendered")
                        }
                    } else if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        loopSpins++
                        if (loopSpins % 500 == 0) { // Log every ~5 seconds of spinning
                            android.util.Log.d("StreamDebug", "Drain loop spinning, no output ready yet...")
                        }
                    } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        android.util.Log.d("StreamDebug", "Decoder format changed: ${codec.outputFormat}")
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("StreamDebug", "Output drain loop crashed", e)
            }
        }
    }

    private fun stopEverything() {
        job.cancel()
        socket?.close()
        wifiLock?.release()
        decoder?.stop()
        decoder?.release()
        decoderStarted = false
    }

    override fun onDestroy() {
        super.onDestroy()
        stopEverything()
    }

    companion object {
        private fun hexToBytes(hex: String): ByteArray {
            val len = hex.length
            val data = ByteArray(len / 2)
            var i = 0
            while (i < len) {
                data[i / 2] = ((Character.digit(hex[i], 16) shl 4)
                        + Character.digit(hex[i + 1], 16)).toByte()
                i += 2
            }
            return data
        }
    }
}
