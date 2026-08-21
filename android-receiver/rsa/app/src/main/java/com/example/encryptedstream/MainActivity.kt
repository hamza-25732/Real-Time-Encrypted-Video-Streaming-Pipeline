package com.example.encryptedstream

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.wifi.WifiManager
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private val TAG = "RSA ENCRYPTION"

    // ---------------- CONFIGURATION ----------------
    private val PYTHON_SERVER_IP = "192.168.18.79"
    private val TCP_PORT = 5001 // Dedicated TCP Handshake port
    private val UDP_PORT = 5000 // Dedicated UDP Video port
    private val MULTICAST_GROUP = "224.1.1.1"
    private val PACKET_BUFFER_SIZE = 2048

    // Hybrid Pipeline State
    private var dynamicSecretKey: SecretKeySpec? = null

    private val gcmCipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var isSurfaceReady = false
    private var pipelineStarted = false
    private var activeSurface: Surface? = null

    // Video Pipeline Variables
    private lateinit var surfaceView: SurfaceView
    private var decoder: MediaCodec? = null
    private var socket: MulticastSocket? = null
    private var wifiLock: WifiManager.MulticastLock? = null

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.IO + job)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        surfaceView = SurfaceView(this)
        setContentView(surfaceView)
        surfaceView.holder.addCallback(this)

        // As soon as the app opens, start the RSA TCP handshake in the background
        startRsaHandshake()
    }

    // ---------------- PHASE 1: HYBRID RSA HANDSHAKE ----------------
    private fun startRsaHandshake() {
        scope.launch {
            try {
                Log.d(TAG, "Generating RSA-2048 Key Pair...")
                val keyGen = KeyPairGenerator.getInstance("RSA")
                keyGen.initialize(2048)
                val keyPair = keyGen.generateKeyPair()

                val pubKeyBytes = keyPair.public.encoded
                val base64Key = Base64.encodeToString(pubKeyBytes, Base64.NO_WRAP)
                val pemKey = "-----BEGIN PUBLIC KEY-----\n$base64Key\n-----END PUBLIC KEY-----"

                Log.d(TAG, "Connecting to Python TCP Server at $PYTHON_SERVER_IP:$TCP_PORT...")
                Socket(PYTHON_SERVER_IP, TCP_PORT).use { socket ->
                    val outStream = socket.getOutputStream()
                    outStream.write(pemKey.toByteArray())
                    outStream.flush()
                    Log.d(TAG, "RSA Public Key Sent. Waiting for AES Key...")

                    val inStream = socket.getInputStream()
                    val encryptedAesKey = ByteArray(256)
                    var bytesRead = 0
                    while (bytesRead < 256) {
                        val read = inStream.read(encryptedAesKey, bytesRead, 256 - bytesRead)
                        if (read == -1) break
                        bytesRead += read
                    }

                    val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
                    val oaepParams = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
                    cipher.init(Cipher.DECRYPT_MODE, keyPair.private, oaepParams)

                    val decryptedAesBytes = cipher.doFinal(encryptedAesKey)
                    dynamicSecretKey = SecretKeySpec(decryptedAesBytes, "AES")

                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "RSA Handshake Success!", Toast.LENGTH_SHORT).show()
                    }
                    Log.d(TAG, "AES Key successfully received and decrypted via RSA.")

                    // Try to start the video pipeline if the screen is ready
                    tryStartVideoPipeline()
                }
            } catch (e: Exception) {
                Log.e(TAG, "RSA Handshake Failed", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Handshake Failed. Check IP/Server.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ---------------- PIPELINE SYNCHRONIZATION ----------------
    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        activeSurface = holder.surface
        isSurfaceReady = true
        tryStartVideoPipeline()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopEverything()
    }

    @Synchronized
    private fun tryStartVideoPipeline() {
        // Video only starts when BOTH the screen is ready AND the RSA handshake has provided the AES key
        if (isSurfaceReady && dynamicSecretKey != null && !pipelineStarted) {
            pipelineStarted = true
            startDecoder(activeSurface!!)
            startUdpReceiver()
            startOutputDrainLoop()
        }
    }

    // ---------------- PHASE 2: MEDIACODEC SETUP ----------------
    private fun startDecoder(surface: Surface) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
        format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)

        decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, surface, null, 0)
            start()
        }
    }

    // ---------------- PHASE 3: UDP RECEIVE + DECRYPT LOOP ----------------
    private fun startUdpReceiver() {
        scope.launch {
            try {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wifi.createMulticastLock("streamLock").apply { acquire() }

                socket = MulticastSocket(UDP_PORT).apply {
                    receiveBufferSize = 2 * 1024 * 1024
                    joinGroup(InetAddress.getByName(MULTICAST_GROUP))
                }

                val buffer = ByteArray(PACKET_BUFFER_SIZE)
                var expectedSeq = -1

                Log.d(TAG, "Listening for UDP Multicast Video on $MULTICAST_GROUP:$UDP_PORT...")

                while (job.isActive) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket?.receive(packet)

                    val seqBytes = packet.data.copyOfRange(0, 4)
                    val currentSeq = java.nio.ByteBuffer.wrap(seqBytes).int

                    if (expectedSeq != -1 && currentSeq != expectedSeq) {
                        if (currentSeq < expectedSeq) continue   // late/reordered packet — skip, don't flush
                        nalBuffer.reset()                        // genuine gap —dynam discard partial frame
                        frameAccumulator.reset()
                    }
                    expectedSeq = currentSeq + 1

                    val data = packet.data.copyOfRange(0, packet.length)
                    val decrypted = decryptPacket(data) ?: continue

                    extractAndFeedNals(decrypted)
                }
            } catch (e: Exception) {
                Log.e("StreamDebug", "Receive loop crashed", e)
            }
        }
    }

    private fun decryptPacket(packet: ByteArray): ByteArray? {
        if (packet.size < 4 + 12 + 16) return null

        val nonce = packet.copyOfRange(4, 16)
        val ciphertextWithTag = packet.copyOfRange(16, packet.size)

        return try {
            val spec = GCMParameterSpec(128, nonce)
            gcmCipher.init(Cipher.DECRYPT_MODE, dynamicSecretKey, spec)
            gcmCipher.doFinal(ciphertextWithTag)
        } catch (e: Exception) {
            null
        }
    }

    // ---------------- PHASE 4: NAL UNIT REASSEMBLY ----------------
    private val nalBuffer = ByteArrayOutputStream()
    private val MAX_NAL_BUFFER_BYTES = 200_000

    private fun extractAndFeedNals(newBytes: ByteArray) {
        nalBuffer.write(newBytes)
        val data = nalBuffer.toByteArray()
        val markers = findStartCodeIndices(data)

        if (markers.size < 2) {
            if (data.size > MAX_NAL_BUFFER_BYTES) {
                Log.w("StreamDebug", "NAL buffer overflow (${data.size} bytes), resetting")
                nalBuffer.reset()
            }
            return
        }

        for (i in 0 until markers.size - 1) {
            val nal = data.copyOfRange(markers[i], markers[i + 1])
            feedToDecoder(nal)
        }

        val remainder = data.copyOfRange(markers.last(), data.size)
        nalBuffer.reset()
        nalBuffer.write(remainder)
    }

    private fun findStartCodeIndices(data: ByteArray): List<Int> {
        val indices = mutableListOf<Int>()
        var i = 0
        while (i < data.size - 2) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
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

    // ---------------- PHASE 5: FEED DECODED H264 BYTES INTO MEDIACODEC ----------------
    private fun feedToDecoder(chunk: ByteArray) {
        if (chunk.size < 4) return

        var offset = 0
        if (chunk[0] == 0.toByte() && chunk[1] == 0.toByte() && chunk[2] == 0.toByte() && chunk[3] == 1.toByte()) {
            offset = 4
        } else if (chunk[0] == 0.toByte() && chunk[1] == 0.toByte() && chunk[2] == 1.toByte()) {
            offset = 3
        } else {
            return
        }

        val nalType = chunk[offset].toInt() and 0x1F

        if (nalType == 7) {
            cachedSps = chunk.copyOf()
            return
        }
        if (nalType == 8) {
            cachedPps = chunk.copyOf()
            return
        }

        frameAccumulator.write(chunk)

        if (nalType == 1 || nalType == 5) {
            val payload = frameAccumulator.toByteArray()
            frameAccumulator.reset()

            val codec = decoder ?: return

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
                    codec.queueInputBuffer(index, 0, configData.size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                    configSent = true
                    Log.e("StreamDebug", ">>> SENT HARDWARE CODEC CONFIG <<<")
                }
            }

            if (configSent) {
                val index = codec.dequeueInputBuffer(10_000)
                if (index >= 0) {
                    val buffer = codec.getInputBuffer(index) ?: return
                    buffer.clear()
                    buffer.put(payload)
                    codec.queueInputBuffer(index, 0, payload.size, System.nanoTime() / 1000, 0)
                }
            }
        }
    }

    // ---------------- PHASE 6: DEDICATED OUTPUT-DRAIN LOOP ----------------
    private fun startOutputDrainLoop() {
        scope.launch {
            val bufferInfo = MediaCodec.BufferInfo()

            try {
                while (job.isActive) {
                    val codec = decoder ?: break
                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)

                    if (outputIndex >= 0) {
                        // THE LATENCY KILLER
                        // Bypass the Android presentation clock completely.
                        // Paint the NAL unit to the glass immediately.
                        codec.releaseOutputBuffer(outputIndex, true)
                    }
                }
            } catch (e: Exception) {
                Log.e("StreamDebug", "Output drain loop crashed", e)
            }
        }
    }

    private fun stopEverything() {
        job.cancel()
        socket?.close()
        wifiLock?.release()
        decoder?.stop()
        decoder?.release()
        pipelineStarted = false
    }

    override fun onDestroy() {
        super.onDestroy()
        stopEverything()
    }
}