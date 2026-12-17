package ir.dictorfa.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class MainActivity : Activity() {

    // Palette copied from the Windows app's dark theme.
    private val bg = Color.rgb(24, 26, 32)
    private val card = Color.rgb(32, 35, 43)
    private val subtle = Color.rgb(42, 46, 57)
    private val accent = Color.rgb(52, 211, 153)
    private val accentFg = Color.rgb(9, 25, 19)
    private val danger = Color.rgb(248, 113, 113)
    private val textPrimary = Color.rgb(242, 244, 248)
    private val textSecondary = Color.rgb(156, 165, 181)

    private val ui = Handler(Looper.getMainLooper())
    private val engine = Executors.newSingleThreadExecutor()
    private var engineReady = false

    private lateinit var status: TextView
    private lateinit var output: EditText
    private lateinit var micButton: TextView
    private lateinit var fileButton: Button
    private lateinit var cancelButton: Button
    private lateinit var progress: ProgressBar
    private lateinit var srtBox: CheckBox
    private val langButtons = LinkedHashMap<String, Button>()
    private var lang = "auto"

    // dictation state
    @Volatile private var recording = false
    private var handsFree = false
    private var pressedAt = 0L
    private var recorder: Thread? = null

    private var busyFile = false
    private var lastWasSrt = false

    private val lowCpu get() = Runtime.getRuntime().availableProcessors() <= 4

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        loadEngine()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStop() {
        super.onStop()
        if (recording) stopDictation()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int = 14) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }

    private fun styled(b: Button, primary: Boolean = false) = b.apply {
        isAllCaps = false
        setTextColor(if (primary) accentFg else textPrimary)
        background = rounded(if (primary) accent else subtle)
        stateListAnimator = null
        setPadding(dp(14), dp(10), dp(14), dp(10))
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(16), dp(40), dp(16), dp(16))
        }

        root.addView(TextView(this).apply {
            text = "Dictor-FA"
            textSize = 24f; typeface = Typeface.DEFAULT_BOLD; setTextColor(textPrimary)
        })
        status = TextView(this).apply {
            text = "در حال بارگذاری مدل…"
            textSize = 13f; setTextColor(textSecondary)
            setPadding(0, dp(2), 0, dp(12))
        }
        root.addView(status)

        // language: Auto / Persian / English
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        listOf("auto" to "Auto FA+EN", "fa" to "فارسی", "en" to "English").forEach { (code, label) ->
            val b = styled(Button(this).apply { text = label; textSize = 13f })
            b.setOnClickListener { setLang(code) }
            langButtons[code] = b
            langRow.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            })
        }
        root.addView(langRow)

        // result box
        output = EditText(this).apply {
            hint = "متن اینجا ظاهر می‌شود"
            setHintTextColor(textSecondary); setTextColor(textPrimary)
            textSize = 17f
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            background = rounded(card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        root.addView(output, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(12); bottomMargin = dp(12)
        })

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
        }
        root.addView(progress)

        srtBox = CheckBox(this).apply {
            text = "خروجی زیرنویس SRT (برای فایل صوتی)"
            setTextColor(textSecondary); textSize = 13f
            buttonTintList = android.content.res.ColorStateList.valueOf(accent)
        }
        root.addView(srtBox)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fileButton = styled(Button(this).apply { text = "فایل صوتی" })
        fileButton.setOnClickListener { pickFile() }
        cancelButton = styled(Button(this).apply { text = "لغو" })
        cancelButton.visibility = View.GONE
        cancelButton.setOnClickListener { Native.cancelFile() }
        val copy = styled(Button(this).apply { text = "کپی" }).also { it.setOnClickListener { copyText() } }
        val share = styled(Button(this).apply { text = "اشتراک" }).also { it.setOnClickListener { shareText() } }
        val save = styled(Button(this).apply { text = "ذخیره" }).also { it.setOnClickListener { saveText() } }
        for (v in listOf(fileButton, cancelButton, copy, share, save)) {
            actions.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            })
        }
        root.addView(actions)

        micButton = TextView(this).apply {
            text = "نگه دارید و صحبت کنید\nیا یک‌بار بزنید (دست‌آزاد)"
            gravity = Gravity.CENTER; textSize = 16f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(accentFg); background = rounded(accent, 28)
            setPadding(dp(16), dp(26), dp(16), dp(26))
            setOnTouchListener { _, e -> onMicTouch(e) }
        }
        root.addView(micButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        setContentView(root)
        setLang("auto")
        setEnabledState()
    }

    private fun setLang(code: String) {
        lang = code
        langButtons.forEach { (c, b) ->
            val on = c == code
            b.background = rounded(if (on) accent else subtle)
            b.setTextColor(if (on) accentFg else textPrimary)
        }
    }

    private fun setEnabledState() {
        val ok = engineReady && !busyFile
        micButton.alpha = if (engineReady && !busyFile) 1f else 0.4f
        fileButton.isEnabled = ok
        fileButton.alpha = if (ok) 1f else 0.4f
        langButtons.values.forEach { it.isEnabled = !recording && !busyFile }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ engine

    private fun loadEngine() {
        engine.execute {
            try {
                val dir = File(filesDir, "models").apply { mkdirs() }
                val asr = copyAsset("en-fa.tzf.gz", dir)
                val vad = copyAsset("silero_vad.onnx.gz", dir)
                val cores = Runtime.getRuntime().availableProcessors()
                val threads = (cores - 1).coerceIn(1, 4)
                val (ok, msg) = Native.loadModels(asr.path, vad.path, threads).native()
                ui.post {
                    if (ok) {
                        engineReady = true
                        status.text = "آماده · آفلاین · فارسی و انگلیسی"
                    } else status.text = "خطا در بارگذاری مدل: $msg"
                    setEnabledState()
                }
            } catch (e: Throwable) {
                ui.post { status.text = "خطا در بارگذاری مدل: ${e.javaClass.simpleName}: ${e.message}" }
            }
        }
    }

    /** Copies a model out of the APK itself (works even if AssetManager cannot see it). */
    private fun copyAsset(name: String, dir: File): File {
        val out = File(dir, name)
        val done = File(dir, "$name.ok")
        if (out.exists() && done.exists()) return out
        done.delete()
        val tmp = File(dir, "$name.part")
        java.util.zip.ZipFile(applicationInfo.sourceDir).use { zip ->
            val stem = name.removeSuffix(".gz")
            val entry = zip.getEntry("assets/$name")
                ?: zip.entries().asSequence().firstOrNull { it.name.contains(stem) }
                ?: throw java.io.FileNotFoundException(
                    "$name not in APK. Files: " + zip.entries().asSequence()
                        .map { it.name }.filter { !it.startsWith("res/") && !it.startsWith("META-INF") }
                        .take(12).joinToString(", ")
                )
            zip.getInputStream(entry).use { i -> FileOutputStream(tmp).use { o -> i.copyTo(o, 1 shl 16) } }
        }
        out.delete()
        if (!tmp.renameTo(out)) throw java.io.IOException("rename failed: $name")
        done.writeText("1")
        return out
    }

    // ------------------------------------------------------------------ dictation

    private fun onMicTouch(e: MotionEvent): Boolean {
        if (!engineReady || busyFile) return true
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                if (recording && handsFree) { stopDictation(); return true }
                if (recorder?.isAlive == true) return true   // still finalizing the last take
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
                    return true
                }
                pressedAt = SystemClock.uptimeMillis()
                handsFree = false
                startDictation()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (recording && !handsFree) {
                    if (SystemClock.uptimeMillis() - pressedAt < 350) {
                        handsFree = true   // quick tap: keep listening until the next tap
                        micButton.text = "در حال گوش دادن… برای پایان بزنید"
                    } else stopDictation()
                }
            }
        }
        return true
    }

    private fun startDictation() {
        val (ok, msg) = Native.liveStart(lang, lowCpu).native()
        if (!ok) { toast(msg); return }
        recording = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        micButton.background = rounded(danger, 28)
        micButton.text = "● در حال ضبط…"
        status.text = "در حال گوش دادن…"
        output.setText("")
        setEnabledState()

        recorder = thread(name = "dictation") {
            val rate = 16000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
            val chunk = 1280 // 80 ms
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_FLOAT, maxOf(min, rate * 4 * 4))
            } catch (e: Exception) { null }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                ui.post { toast("میکروفن در دسترس نیست"); recording = false; resetMic() }
                return@thread
            }
            val buf = FloatArray(chunk)
            rec.startRecording()
            try {
                while (recording) {
                    val n = rec.read(buf, 0, chunk, AudioRecord.READ_BLOCKING)
                    if (n <= 0) break
                    val (ok2, text) = Native.livePush(buf, n).native()
                    if (ok2) ui.post { if (recording) setLiveText(text) }
                }
            } finally {
                rec.stop(); rec.release()
            }
            val (okF, finalText) = Native.liveFinish().native()
            ui.post {
                if (okF) output.setText(finalText)
                lastWasSrt = false
                resetMic()
            }
        }
    }

    private fun setLiveText(t: String) {
        output.setText(t)
        output.setSelection(t.length)
    }

    private fun stopDictation() {
        recording = false
        status.text = "در حال نهایی‌کردن…"
    }

    private fun resetMic() {
        recording = false; handsFree = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        micButton.background = rounded(accent, 28)
        micButton.text = "نگه دارید و صحبت کنید\nیا یک‌بار بزنید (دست‌آزاد)"
        status.text = "آماده · آفلاین · فارسی و انگلیسی"
        setEnabledState()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 1 && res.firstOrNull() != PackageManager.PERMISSION_GRANTED) toast("برای دیکته به مجوز میکروفن نیاز است")
    }

    // ------------------------------------------------------------------ audio files

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*", "application/ogg"))
        }
        startActivityForResult(i, REQ_PICK)
    }

    private fun handleIntent(i: Intent?) {
        i ?: return
        val uri: Uri? = when (i.action) {
            Intent.ACTION_SEND -> @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
            Intent.ACTION_VIEW -> i.data
            else -> null
        }
        if (uri != null) {
            setIntent(Intent())
            ui.post { waitForEngineThen { transcribe(uri) } }
        }
    }

    private fun waitForEngineThen(run: () -> Unit) {
        if (engineReady) run() else ui.postDelayed({ waitForEngineThen(run) }, 400)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQ_PICK -> data?.data?.let { transcribe(it) }
            REQ_SAVE -> data?.data?.let { u ->
                contentResolver.openOutputStream(u)?.use { it.write(output.text.toString().toByteArray()) }
                toast("ذخیره شد")
            }
        }
    }

    private fun displayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (e: Exception) { null }

    private fun transcribe(uri: Uri) {
        if (busyFile || recording) return
        busyFile = true
        val srt = srtBox.isChecked
        val name = displayName(uri) ?: "audio"
        status.text = "در حال آماده‌سازی: $name"
        progress.visibility = View.VISIBLE; progress.progress = 0
        cancelButton.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        output.setText("")
        setEnabledState()

        engine.execute {
            val ext = name.substringAfterLast('.', "")
            val tmp = File(cacheDir, "import." + ext.ifEmpty { "bin" })
            val result: Pair<Boolean, String> = try {
                contentResolver.openInputStream(uri)!!.use { i -> FileOutputStream(tmp).use { o -> i.copyTo(o, 1 shl 16) } }
                ui.post { status.text = "در حال ترنسکرایب: $name" }
                Native.transcribeFile(tmp.path, lang, srt, lowCpu, object : Native.Progress {
                    override fun onProgress(percent: Int) { ui.post { progress.progress = percent } }
                }).native()
            } catch (e: Exception) {
                false to (e.message ?: "error")
            } finally { tmp.delete() }
            ui.post {
                busyFile = false
                progress.visibility = View.GONE; cancelButton.visibility = View.GONE
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                status.text = "آماده · آفلاین · فارسی و انگلیسی"
                if (result.first) { output.setText(result.second); lastWasSrt = srt }
                else if (result.second != "cancelled") toast(result.second) else toast("لغو شد")
                setEnabledState()
            }
        }
    }

    // ------------------------------------------------------------------ result actions

    private fun copyText() {
        val t = output.text.toString()
        if (t.isEmpty()) return
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Dictor-FA", t))
        toast("کپی شد")
    }

    private fun shareText() {
        val t = output.text.toString()
        if (t.isEmpty()) return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, t)
        }, null))
    }

    private fun saveText() {
        if (output.text.isEmpty()) return
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, if (lastWasSrt) "transcript.srt" else "transcript.txt")
        }, REQ_SAVE)
    }

    companion object {
        private const val REQ_PICK = 10
        private const val REQ_SAVE = 11
    }
}
