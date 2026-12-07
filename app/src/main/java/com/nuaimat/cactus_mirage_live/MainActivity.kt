package com.nuaimat.cactus_mirage_live

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val IMG_W = 480   // upright model input
        private const val IMG_H = 640
        private val LANGS = arrayOf("en", "de", "fr", "es", "it", "nl", "pl")
    }

    private lateinit var previewView: PreviewView
    private lateinit var overlayView: OverlayView
    private lateinit var statusText: TextView
    private lateinit var sceneText: TextView
    private lateinit var fpsText: TextView

    private val engine = CactusEngine()
    private val engineExecutor = Executors.newSingleThreadExecutor()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var ready = false
    @Volatile private var confPct = 25
    @Volatile private var showMasks = true
    @Volatile private var showOcr = true
    @Volatile private var showScene = true
    @Volatile private var language = "en"
    private var targetFps = 6
    @Volatile private var lastJson: String = ""
    @Volatile private var lastErrorShown: String = ""
    @Volatile private var framesSeen = 0L
    @Volatile private var describesOk = 0L
    @Volatile private var describesFail = 0L
    @Volatile private var firstFrameAnnounced = false
    @Volatile private var useFront = false
    private var provider: ProcessCameraProvider? = null
    private var frameMsEma = 0.0

    private val prefs by lazy { getSharedPreferences("mirage", MODE_PRIVATE) }

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else setStatus("Camera permission denied — tap status to retry")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        hideSystemBars()
        previewView = findViewById(R.id.preview)
        overlayView = findViewById(R.id.overlay)
        statusText = findViewById(R.id.statusText)
        sceneText = findViewById(R.id.sceneText)
        fpsText = findViewById(R.id.fpsText)
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER

        loadPrefs()

        findViewById<ImageButton>(R.id.btn_settings).setOnClickListener { showSettings() }
        findViewById<ImageButton>(R.id.btn_json).setOnClickListener { showJson() }
        findViewById<ImageButton>(R.id.btn_flip).setOnClickListener {
            useFront = !useFront
            overlayView.clearResult()
            bindUseCases()
            setStatus(if (useFront) "front camera" else "back camera")
        }
        statusText.setOnClickListener { requestPermission.launch(Manifest.permission.CAMERA) }

        prepareModel()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }
        startWatchdog()
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            val controller = window.decorView.windowInsetsController
            if (controller != null) {
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.statusBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    /** Periodically report progress even while describe() is mid-flight, and detect a silent analyzer. */
    private fun startWatchdog() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (!isFinishing && !isDestroyed) {
                    when {
                        provider == null -> fpsText.text = "camera not bound"
                        !ready -> fpsText.text = "model loading…"
                        framesSeen == 0L -> fpsText.text = "frames=0 — analyzer silent (camera bound, no YUV frames)"
                        describesOk == 0L && describesFail == 0L ->
                            fpsText.text = "frames=$framesSeen — describe() in flight (first one is slow on Tensor)"
                        else -> {} // analyzeFrame already updates fpsText with full stats
                    }
                    handler.postDelayed(this, 2500)
                }
            }
        }, 2000)
    }

    // ---- model ----

    private fun prepareModel() {
        setStatus("Loading Mirage model (21.6 MB)…")
        engineExecutor.submit {
            try {
                val bytes = assets.open("mirage.cact").use { it.readBytes() }
                // 4 threads: 6 pegged Tensor G1 to 78 C in v1; 4 is cooler and similar on sustained load
                val threads = minOf(4, Runtime.getRuntime().availableProcessors())
                engine.setThreads(threads)
                val rc = engine.load(bytes)
                if (rc < 0) { setStatus("load failed: ${engine.lastError()}"); return@submit }
                if (engine.modelsLoaded() and 4 == 0) {
                    setStatus("mirage.cact is not a Mirage vision archive"); return@submit
                }
                ready = true
                val vn = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }
                setStatus("Mirage v$vn ready · ${bytes.size / 1048576} MB · threads $threads · offline")
            } catch (t: Throwable) {
                setStatus("engine error: ${t.message}")
            }
        }
    }

    private fun buildOptions(): String {
        val o = JSONObject()
        val sections = JSONArray()
        sections.put("objects")
        sections.put("text")
        if (showScene) sections.put("scene")
        o.put("sections", sections)
        val fields = JSONArray()
        fields.put("bbox")
        fields.put("score")
        if (showMasks) fields.put("mask")
        o.put("fields", fields)
        if (showMasks) o.put("mask_format", "polygons")
        o.put("conf", confPct / 100.0)
        o.put("text_conf", confPct / 100.0)
        o.put("max_objects", 20)
        o.put("max_text_lines", 12)
        o.put("max_tokens", 256)
        return o.toString()
    }

    // ---- camera ----

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                provider = future.get()
                bindUseCases()
            } catch (t: Throwable) {
                setStatus("camera provider failed: ${t.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindUseCases() {
        val p = provider ?: return
        try {
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            @Suppress("DEPRECATION")
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(640, 480))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisExecutor) { frame -> analyzeFrame(frame) }
            p.unbindAll()
            val selector = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA
                           else CameraSelector.DEFAULT_BACK_CAMERA
            p.bindToLifecycle(this, selector, preview, analysis)
        } catch (t: Throwable) {
            setStatus("camera bind failed: ${t.message}")
        }
    }

    private fun analyzeFrame(frame: ImageProxy) {
        try {
            if (!ready) return
            framesSeen++
            if (!firstFrameAnnounced) {
                firstFrameAnnounced = true
                Log.d("Mirage", "first analysis frame: ${frame.width}x${frame.height} rot=${frame.imageInfo.rotationDegrees} fmt=${frame.format}")
                setStatus("first frame analyzing — first describe can take 5–20 s on Tensor…")
            }
            val t0 = System.nanoTime()
            val rot = frame.imageInfo.rotationDegrees
            val rgb = FrameConverter.toUprightRgb(frame, rot, IMG_W, IMG_H)
            val json = engine.describe(rgb, IMG_W, IMG_H, buildOptions(), language)
            if (json == null) {
                describesFail++
                val err = engine.lastError()
                Log.e("Mirage", "describe FAILED frame=$framesSeen err='$err'")
                setStatus("describe failed (#$describesFail)")
                handler.post { fpsText.text = "engine error: $err" }
                return
            }
            describesOk++
            lastJson = json
            val res = MirageJson.parse(json)
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            frameMsEma = if (frameMsEma == 0.0) ms else frameMsEma * 0.85 + ms * 0.15
            Log.d("Mirage", "describe ok frame=$framesSeen ms=${ms.toInt()}" +
                " json=${json.length}B objs=${res.objects.size} text=${res.texts.size}")
            handler.post {
                overlayView.setResult(res, IMG_W, IMG_H, showMasks, showOcr)
                val parts = ArrayList<String>()
                if (showScene && res.sceneSummary.isNotEmpty()) parts.add(res.sceneSummary)
                if (res.relationSummary.isNotEmpty()) parts.add("relations: ${res.relationSummary}")
                sceneText.text = parts.joinToString("\n")
                fpsText.text = String.format(
                    "frames=%d ok=%d fail=%d · %.0f ms · ~%.1f fps · %d objects · %d text",
                    framesSeen, describesOk, describesFail, ms, 1000.0 / frameMsEma.coerceAtLeast(1.0),
                    res.objects.size, res.texts.size
                )
            }
        } catch (t: Throwable) {
            Log.e("Mirage", "frame error", t)
            setStatus("frame error: ${t.message}")
        } finally {
            frame.close()
        }
    }

    // ---- settings & JSON ----

    private fun loadPrefs() {
        confPct = prefs.getInt("conf_pct", 25)
        showMasks = prefs.getBoolean("masks", true)
        showOcr = prefs.getBoolean("ocr", true)
        showScene = prefs.getBoolean("scene", true)
        language = prefs.getString("lang", "en")!!
        targetFps = prefs.getInt("fps", 6)
    }

    private fun showSettings() {
        val ll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val confLabel = TextView(this).apply {
            text = "min confidence: ${confPct / 100.0}"
        }
        val seek = SeekBar(this).apply {
            max = 65
            progress = confPct - 15
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    confPct = 15 + p
                    confLabel.text = "min confidence: ${confPct / 100.0}"
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        val cbMasks = CheckBox(this).apply {
            text = "segmentation masks"; isChecked = showMasks
            setOnCheckedChangeListener { _, v -> showMasks = v }
        }
        val cbOcr = CheckBox(this).apply {
            text = "OCR text boxes"; isChecked = showOcr
            setOnCheckedChangeListener { _, v -> showOcr = v }
        }
        val cbScene = CheckBox(this).apply {
            text = "scene description"; isChecked = showScene
            setOnCheckedChangeListener { _, v -> showScene = v }
        }
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
        }
        langRow.addView(TextView(this).apply { text = "description language" })
        val langSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, LANGS)
            setSelection(LANGS.indexOf(language).coerceAtLeast(0))
        }
        langRow.addView(langSpinner)
        val fpsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
        }
        fpsRow.addView(TextView(this).apply { text = "max analysis fps" })
        val fpsSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_item,
                arrayOf("2", "4", "6", "8", "12")
            )
            setSelection(arrayOf("2", "4", "6", "8", "12").indexOf(targetFps.toString()).coerceAtLeast(0))
        }
        fpsRow.addView(fpsSpinner)

        ll.addView(confLabel); ll.addView(seek)
        ll.addView(cbMasks); ll.addView(cbOcr); ll.addView(cbScene)
        ll.addView(langRow); ll.addView(fpsRow)

        val oldFps = targetFps
        AlertDialog.Builder(this)
            .setTitle("Mirage settings")
            .setView(ScrollView(this).apply { addView(ll) })
            .setPositiveButton("Apply") { _, _ ->
                language = LANGS[langSpinner.selectedItemPosition]
                targetFps = Integer.parseInt(fpsSpinner.selectedItem as String)
                prefs.edit()
                    .putInt("conf_pct", confPct)
                    .putBoolean("masks", showMasks)
                    .putBoolean("ocr", showOcr)
                    .putBoolean("scene", showScene)
                    .putString("lang", language)
                    .putInt("fps", targetFps)
                    .apply()
                if (targetFps != oldFps) bindUseCases()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showJson() {
        val tv = TextView(this).apply {
            text = lastJson.ifEmpty { "no frames yet" }
            setTextIsSelectable(true)
            textSize = 10f
            setPadding(24, 16, 24, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("describe() JSON")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Close", null)
            .show()
    }

    private fun setStatus(s: String) { handler.post { statusText.text = s } }

    override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown()
        engineExecutor.shutdown()
    }
}
