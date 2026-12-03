package com.example.glasses

import android.app.Activity
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.util.Base64
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * AI Smart Glasses phone app = the "brain".
 *
 * The glasses (ESP32-S3) join this phone's hotspot and send photo + voice to
 * http://<phone IP>:5000/ask.
 *   ONLINE : Gemini hears the voice (needs "hey glasses"), looks at the photo and answers.
 *   OFFLINE: no internet (or "Offline mode" ticked): on-device ML Kit reads text (OCR) and names
 *            objects in the photo. Voice words cannot be understood offline, so any speech
 *            triggers a description.
 * The answer is spoken with Android text-to-speech and sent back as a 16 kHz WAV for the glasses speaker.
 * Keep this app open (the screen stays on) while using the glasses.
 */
class MainActivity : Activity() {

    private val port = 5000
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var apiKey = ""
    @Volatile private var model = "gemini-2.5-flash"
    @Volatile private var forceOffline = false

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private val ttsLatches = ConcurrentHashMap<String, CountDownLatch>()
    private val ttsErrors = ConcurrentHashMap.newKeySet<String>()

    private val textRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val labeler by lazy {
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.6f).build())
    }

    private lateinit var keyBox: EditText
    private lateinit var modelBox: EditText
    private lateinit var offlineBox: CheckBox
    private lateinit var startBtn: Button
    private lateinit var statusView: TextView
    private lateinit var ipView: TextView
    private lateinit var photoView: ImageView
    private lateinit var heardView: TextView
    private lateinit var replyView: TextView

    private val prompt = """You are the voice assistant inside smart glasses. You receive a photo of what the wearer is looking at and a short audio recording of the wearer speaking.

Rules:
- The wearer must start with the wake phrase "hey glasses" (accept small mishearings such as "hey glass" or "hay glasses"). If the audio does not start with the wake phrase, or it is background noise, music or other people talking, the reply must be exactly IGNORE.
- If the wearer said only the wake phrase, describe what is in front of them.
- Otherwise answer what the wearer asked about the scene, in one or two short, natural spoken sentences, plain text only, no markdown.

Respond in exactly this format:
HEARD: <what you heard the wearer say>
REPLY: <your spoken answer, or IGNORE>"""

    // ---------------------------------------------------------------- UI
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = getSharedPreferences("glasses", MODE_PRIVATE)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply { text = "AI Smart Glasses"; textSize = 24f })

        keyBox = EditText(this).apply {
            hint = "Gemini API key (leave empty for offline only)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("key", ""))
        }
        modelBox = EditText(this).apply {
            hint = "Gemini model"
            setText(prefs.getString("model", "gemini-2.5-flash"))
            setSingleLine()
        }
        offlineBox = CheckBox(this).apply {
            text = "Offline mode (no Gemini, on-device only)"
            isChecked = prefs.getBoolean("offline", false)
        }
        startBtn = Button(this).apply { text = "START" }
        statusView = TextView(this).apply { text = "Stopped"; textSize = 16f }
        ipView = TextView(this).apply { text = "" }
        photoView = ImageView(this).apply { adjustViewBounds = true }
        heardView = TextView(this).apply { text = "You said: -"; textSize = 16f }
        replyView = TextView(this).apply { text = "Glasses answered: -"; textSize = 16f }

        root.addView(keyBox)
        root.addView(modelBox)
        root.addView(offlineBox)
        root.addView(startBtn)
        root.addView(statusView)
        root.addView(TextView(this).apply {
            text = "Type this IP into the glasses setup page (PC server IP box):"
        })
        root.addView(ipView)
        root.addView(photoView)
        root.addView(heardView)
        root.addView(replyView)
        setContentView(ScrollView(this).apply { addView(root) })

        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.US
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        utteranceId?.let { ttsLatches[it]?.countDown() }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        utteranceId?.let { ttsErrors.add(it); ttsLatches[it]?.countDown() }
                    }
                })
            } else {
                setStatus("Text-to-speech is not available on this phone")
            }
        }

        offlineBox.setOnCheckedChangeListener { _, checked ->
            forceOffline = checked
            prefs.edit().putBoolean("offline", checked).apply()
        }
        forceOffline = offlineBox.isChecked

        startBtn.setOnClickListener {
            if (serverSocket == null) {
                apiKey = keyBox.text.toString().trim()
                model = modelBox.text.toString().trim().ifEmpty { "gemini-2.5-flash" }
                prefs.edit().putString("key", apiKey).putString("model", model).apply()
                startServer()
            } else {
                stopServer()
            }
        }
    }

    override fun onDestroy() {
        stopServer()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun setStatus(s: String) = runOnUiThread { statusView.text = s }

    private fun localIps(): String {
        val sb = StringBuilder()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.inetAddresses) {
                    if (a is Inet4Address) sb.append(a.hostAddress).append("   (").append(ni.name).append(")\n")
                }
            }
        } catch (_: Exception) {
        }
        return if (sb.isEmpty()) "No network found. Turn the phone hotspot ON." else sb.toString().trim()
    }

    private fun isOnline(): Boolean {
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    // ---------------------------------------------------------------- server
    private fun startServer() {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
            serverSocket = ss
        } catch (e: Exception) {
            setStatus("Cannot start server: ${e.message}")
            return
        }
        startBtn.text = "STOP"
        setStatus("Running on port $port. Waiting for the glasses...")
        pool.execute {
            val ss = serverSocket
            try {
                while (ss != null && !ss.isClosed) {
                    val c = ss.accept()
                    pool.execute { handle(c) }
                }
            } catch (_: Exception) {
            }
        }
        pool.execute {   // keep the IP list fresh while running
            while (serverSocket != null) {
                val ips = localIps()
                runOnUiThread { ipView.text = ips }
                Thread.sleep(4000)
            }
        }
    }

    private fun stopServer() {
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        runOnUiThread {
            startBtn.text = "START"
            statusView.text = "Stopped"
        }
    }

    private fun readHead(inp: InputStream): String? {
        val sb = ByteArrayOutputStream()
        var state = 0
        while (sb.size() < 16384) {
            val b = inp.read()
            if (b < 0) return null
            sb.write(b)
            state = when {
                b == 13 && (state == 0 || state == 2) -> state + 1
                b == 10 && (state == 1 || state == 3) -> state + 1
                b == 13 -> 1
                else -> 0
            }
            if (state == 4) return String(sb.toByteArray(), Charsets.ISO_8859_1).trimEnd()
        }
        return null
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val msg = when (code) {
            200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 404 -> "Not Found"; else -> "Server Error"
        }
        val head = "HTTP/1.1 $code $msg\r\nContent-Type: $type\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun handle(c: Socket) {
        c.use { sock ->
            try {
                sock.soTimeout = 60000
                val inp = sock.getInputStream().buffered()
                val out = sock.getOutputStream()
                val head = readHead(inp) ?: return
                val lines = head.split("\r\n")
                val first = lines[0].split(" ")
                if (first.size < 2) return
                val method = first[0]
                val target = first[1]
                val headers = HashMap<String, String>()
                for (i in 1 until lines.size) {
                    val k = lines[i].indexOf(':')
                    if (k > 0) headers[lines[i].substring(0, k).trim().lowercase()] = lines[i].substring(k + 1).trim()
                }
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                val body = ByteArray(len)
                var off = 0
                while (off < len) {
                    val r = inp.read(body, off, len - off)
                    if (r < 0) break
                    off += r
                }
                val path = target.substringBefore('?')
                val query = target.substringAfter('?', "")

                when {
                    method == "GET" && path == "/" ->
                        respond(out, 200, "application/json",
                            ("{\"status\":\"ok\",\"server\":\"android-app\",\"wake_phrase\":\"hey glasses\"," +
                                "\"online\":${isOnline() && !forceOffline}}").toByteArray())

                    method == "GET" && path == "/say" -> {
                        val text = query.split("&").firstOrNull { it.startsWith("text=") }
                            ?.substringAfter("text=")?.let { URLDecoder.decode(it, "UTF-8") }.orEmpty().take(200)
                        if (text.isBlank()) {
                            respond(out, 400, "text/plain", "no text".toByteArray())
                        } else {
                            respond(out, 200, "audio/wav", speechWav(text))
                        }
                    }

                    method == "POST" && path == "/ask" -> handleAsk(out, headers, body)

                    else -> respond(out, 404, "text/plain", "not found".toByteArray())
                }
            } catch (e: Exception) {
                setStatus("Error: ${e.message}")
                try { respond(sock.getOutputStream(), 500, "text/plain", (e.message ?: "error").toByteArray()) } catch (_: Exception) {}
            }
        }
    }

    private fun handleAsk(out: OutputStream, headers: Map<String, String>, body: ByteArray) {
        val jlen = headers["x-jpeg-len"]?.toIntOrNull() ?: 0
        if (jlen < 1000 || body.size - jlen < 3200 || body.size < 2 ||
            body[0] != 0xFF.toByte() || body[1] != 0xD8.toByte()
        ) {
            respond(out, 400, "text/plain", "expected JPEG + PCM".toByteArray())
            return
        }
        val jpeg = body.copyOfRange(0, jlen)
        val pcm = body.copyOfRange(jlen, body.size - (body.size - jlen) % 2)

        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        runOnUiThread { if (bmp != null) photoView.setImageBitmap(bmp) }

        var heard = ""
        var reply = ""
        var ignored = false
        var answered = false
        var modeLabel = "offline"

        if (!forceOffline && apiKey.isNotEmpty() && isOnline()) {
            setStatus("Online: asking Gemini...")
            try {
                val raw = gemini(jpeg, wavHeader(pcm.size, 16000) + pcm)
                heard = Regex("HEARD:\\s*(.*)", RegexOption.IGNORE_CASE).find(raw)
                    ?.groupValues?.get(1)?.lines()?.first()?.trim() ?: ""
                reply = (Regex("REPLY:\\s*([\\s\\S]*)", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.get(1) ?: raw)
                    .replace("*", "").replace("#", "").trim()
                ignored = reply.isBlank() || reply.uppercase().startsWith("IGNORE")
                answered = true
                modeLabel = "online (Gemini)"
            } catch (e: Exception) {
                setStatus("Gemini failed (${e.message}). Using offline mode.")
            }
        }

        if (!answered) {
            setStatus("Offline: reading the picture on the phone...")
            heard = "(offline: spoken words are not understood)"
            reply = describeOffline(bmp)
            ignored = false
        }

        runOnUiThread {
            heardView.text = "Mode: $modeLabel\nYou said: $heard"
            replyView.text = if (ignored) "Glasses answered: (ignored, no wake phrase)" else "Glasses answered: $reply"
        }
        if (ignored) {
            setStatus("Ignored (not addressed to the glasses)")
            respond(out, 204, "text/plain", ByteArray(0))
        } else {
            setStatus("Speaking the answer on the glasses")
            respond(out, 200, "audio/wav", speechWav(reply))
            setStatus("Running. Waiting for the glasses...")
        }
    }

    // ---------------------------------------------------------------- offline description
    private fun joinNatural(items: List<String>): String = when (items.size) {
        0 -> ""
        1 -> items[0]
        else -> items.dropLast(1).joinToString(", ") + " and " + items.last()
    }

    private fun describeOffline(bmp: android.graphics.Bitmap?): String {
        if (bmp == null) return "I could not read the picture."
        val image = InputImage.fromBitmap(bmp, 0)
        val labels = try {
            Tasks.await(labeler.process(image), 20, TimeUnit.SECONDS)
                .sortedByDescending { it.confidence }
                .map { it.text.lowercase() }
                .distinct()
                .take(4)
        } catch (_: Exception) {
            emptyList()
        }
        val text = try {
            Tasks.await(textRecognizer.process(image), 20, TimeUnit.SECONDS)
                .text.replace("\n", " ").trim()
        } catch (_: Exception) {
            ""
        }
        val sb = StringBuilder()
        if (labels.isNotEmpty()) sb.append("I can see ").append(joinNatural(labels)).append(". ")
        if (text.length >= 3) sb.append("There is text that says: ").append(text.take(150)).append(".")
        if (sb.isEmpty()) sb.append("I could not recognize anything clearly.")
        return sb.toString().trim()
    }

    // ---------------------------------------------------------------- Gemini (online)
    private fun gemini(jpeg: ByteArray, wav: ByteArray): String {
        val parts = JSONArray()
        parts.put(JSONObject().put("inline_data", JSONObject()
            .put("mime_type", "image/jpeg").put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))))
        parts.put(JSONObject().put("inline_data", JSONObject()
            .put("mime_type", "audio/wav").put("data", Base64.encodeToString(wav, Base64.NO_WRAP))))
        parts.put(JSONObject().put("text", prompt))
        val payload = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .toString().toByteArray()

        var lastError = "unknown error"
        for (attempt in 1..2) {
            try {
                val conn = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    .openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 10000
                conn.readTimeout = 40000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-goog-api-key", apiKey)
                conn.outputStream.use { it.write(payload) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                if (code !in 200..299) {
                    lastError = "Gemini HTTP $code ${text.take(200)}"
                    if (code == 429 || code >= 500) { Thread.sleep(1000L * attempt); continue }
                    throw IOException(lastError)
                }
                val partsOut = JSONObject(text).getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts")
                val sb = StringBuilder()
                for (i in 0 until partsOut.length()) sb.append(partsOut.getJSONObject(i).optString("text"))
                val result = sb.toString().trim()
                if (result.isEmpty()) throw IOException("empty answer from Gemini")
                return result
            } catch (e: IOException) {
                lastError = e.message ?: "network error"
                if (attempt == 2) break
                Thread.sleep(800L * attempt)
            }
        }
        throw IOException(lastError)
    }

    // ---------------------------------------------------------------- audio helpers
    private fun wavHeader(pcmLen: Int, rate: Int): ByteArray {
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()); bb.putInt(36 + pcmLen); bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray()); bb.putInt(16); bb.putShort(1); bb.putShort(1)
        bb.putInt(rate); bb.putInt(rate * 2); bb.putShort(2); bb.putShort(16)
        bb.put("data".toByteArray()); bb.putInt(pcmLen)
        return bb.array()
    }

    /** Text -> 16 kHz mono 16-bit WAV with a standard 44-byte header (what the ESP32 expects). */
    private fun speechWav(text: String): ByteArray {
        val engine = tts
        if (!ttsReady || engine == null) throw IOException("Text-to-speech not ready")
        val id = "u" + System.nanoTime()
        val file = File(cacheDir, "$id.wav")
        val latch = CountDownLatch(1)
        ttsLatches[id] = latch
        val r = engine.synthesizeToFile(text, null, file, id)
        if (r != TextToSpeech.SUCCESS) {
            ttsLatches.remove(id)
            throw IOException("Text-to-speech refused the text")
        }
        if (!latch.await(30, TimeUnit.SECONDS)) {
            ttsLatches.remove(id)
            throw IOException("Text-to-speech timed out")
        }
        ttsLatches.remove(id)
        if (ttsErrors.remove(id) || !file.exists()) throw IOException("Text-to-speech failed")
        val bytes = file.readBytes()
        file.delete()
        return wavTo16k(bytes)
    }

    private fun wavTo16k(wav: ByteArray): ByteArray {
        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var rate = 22050
        var channels = 1
        var dataStart = -1
        var dataLen = 0
        while (pos + 8 <= wav.size) {
            val id = String(wav, pos, 4, Charsets.ISO_8859_1)
            val size = bb.getInt(pos + 4)
            if (id == "fmt ") {
                channels = bb.getShort(pos + 10).toInt()
                rate = bb.getInt(pos + 12)
            } else if (id == "data") {
                dataStart = pos + 8
                dataLen = if (size <= 0 || dataStart + size > wav.size) wav.size - dataStart else size
                break
            }
            if (size < 0) break
            pos += 8 + size + (size and 1)
        }
        if (dataStart < 0 || channels < 1 || rate < 1) throw IOException("Unexpected speech audio format")
        val frames = dataLen / (2 * channels)
        if (frames < 2) throw IOException("Speech audio was empty")
        val src = ShortArray(frames) { i -> bb.getShort(dataStart + i * 2 * channels) }
        val outFrames = (frames.toLong() * 16000 / rate).toInt()
        val pcm = ByteBuffer.allocate(outFrames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until outFrames) {
            val p = i * rate / 16000.0
            val i0 = p.toInt().coerceAtMost(frames - 1)
            val i1 = minOf(i0 + 1, frames - 1)
            val fr = p - i0
            val v = src[i0] * (1 - fr) + src[i1] * fr
            pcm.putShort(v.toInt().toShort())
        }
        return wavHeader(outFrames * 2, 16000) + pcm.array()
    }
}
