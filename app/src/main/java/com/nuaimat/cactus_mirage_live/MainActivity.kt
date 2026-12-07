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
import java.util.concurrent.TimeUnit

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
    @Volatile private var targetFps = 6
    @Volatile private var lastJson: String = ""
    @Volatile private var framesSeen = 0L
    @Volatile private var describesOk = 0L
    @Volatile private var describesFail = 0L
    @Volatile private var firstFrameAnnounced = false
    @Volatile private var useFront = false
    private var provider: ProcessCameraProvider? = null
    private var frameMsEma = 0.0
    private var lastAnalyzeNs = 0L      // analysis-thread only; enforces targetFps
    private var warnedFormat = false

    private val prefs by lazy { getSharedPreferences("mirage", MODE_PRIVATE) }

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else setStatus(getString(R.string.camera_permission_denied))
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
            // diagnostics are per-camera: reset so stats describe the current lens
            framesSeen = 0; describesOk = 0; describesFail = 0
            firstFrameAnnounced = false; frameMsEma = 0.0; lastAnalyzeNs = 0L
            lastJson = ""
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

    /** Periodically report progress even while describe() is mid-flight, and detect a silent
     *  analyzer. UI updates only while resumed; the tick keeps running otherwise. */
    private fun startWatchdog() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (isDestroyed) return
                if (isFinishing) return
                val resumed = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                if (resumed) {
                    when {
                        provider == null -> fpsText.text = "camera not bound"
                        !ready -> fpsText.text = "model loading…"
                        framesSeen == 0L -> fpsText.text = "frames=0 — analyzer silent (camera bound, no YUV frames)"
                        describesOk == 0L && describesFail == 0L ->
                            fpsText.text = "frames=$framesSeen — describe() in flight (first one is slow on Tensor)"
                        else -> {} // analyzeFrame already updates fpsText with full stats
                    }
                }
                handler.postDelayed(this, 2500)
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
            // enforce the user-selected max analysis rate (skipped frames are cheap: KEEP_ONLY_LATEST)
            val minGapNs = 1_000_000_000L / targetFps.coerceAtLeast(1)
            val nowNs = System.nanoTime()
            if (nowNs - lastAnalyzeNs < minGapNs) return
            lastAnalyzeNs = nowNs
            framesSeen++
            if (!firstFrameAnnounced) {
                firstFrameAnnounced = true
                Log.d("Mirage", "first analysis frame: ${frame.width}x${frame.height} rot=${frame.imageInfo.rotationDegrees} fmt=${frame.format}")
                setStatus("first frame analyzing — first describe can take 5–20 s on Tensor…")
            }
            val t0 = System.nanoTime()
            val rot = frame.imageInfo.rotationDegrees
            val rgb = FrameConverter.toUprightRgb(frame, rot, IMG_W, IMG_H, mirror = useFront)
            if (rgb == null) {
                if (!warnedFormat) {
                    warnedFormat = true
                    Log.w("Mirage", "unsupported image format ${frame.format} — skipping analysis")
                    setStatus("unsupported camera format ${frame.format}")
                }
                return
            }
            // upright stream geometry: the overlay must map onto the real preview aspect,
            // not onto the (possibly stretched) model input constants
            val upW = if (rot == 90 || rot == 270) frame.height else frame.width
            val upH = if (rot == 90 || rot == 270) frame.width else frame.height
            val json = engine.describe(rgb, IMG_W, IMG_H, buildOptions(), language)
            if (json == null) {
                describesFail++
                val err = engine.lastError()
                Log.e("Mirage", "describe FAILED frame=$framesSeen err='$err'")
                setStatus("describe failed (#$describesFail)")
                handler.post { if (!isDestroyed) fpsText.text = "engine error: $err" }
                return
            }
            describesOk++
            lastJson = json
            val res = MirageJson.parse(json)
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            frameMsEma = if (frameMsEma == 0.0) ms else frameMsEma * 0.85 + ms * 0.15
            Log.d("Mirage", "describe ok frame=$framesSeen ms=${ms.toInt()} " +
                "json=${json.length}B objs=${res.objects.size} text=${res.texts.size}")
            handler.post {
                if (isDestroyed) return@post
                overlayView.setResult(res, upW, upH, showMasks, showOcr)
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
            if (!isDestroyed) setStatus("frame error: ${t.message}")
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
            text = getString(R.string.settings_conf, confPct / 100.0)
        }
        val seek = SeekBar(this).apply {
            max = 65
            progress = confPct - 15
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    confPct = 15 + p
                    confLabel.text = getString(R.string.settings_conf, confPct / 100.0)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        val cbMasks = CheckBox(this).apply {
            text = getString(R.string.settings_masks); isChecked = showMasks
            setOnCheckedChangeListener { _, v -> showMasks = v }
        }
        val cbOcr = CheckBox(this).apply {
            text = getString(R.string.settings_ocr); isChecked = showOcr
            setOnCheckedChangeListener { _, v -> showOcr = v }
        }
        val cbScene = CheckBox(this).apply {
            text = getString(R.string.settings_scene); isChecked = showScene
            setOnCheckedChangeListener { _, v -> showScene = v }
        }
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
        }
        langRow.addView(TextView(this).apply { text = getString(R.string.settings_lang) })
        val langSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, LANGS)
            setSelection(LANGS.indexOf(language).coerceAtLeast(0))
        }
        langRow.addView(langSpinner)
        val fpsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
        }
        fpsRow.addView(TextView(this).apply { text = getString(R.string.settings_fps) })
        val fpsValues = arrayOf("2", "4", "6", "8", "12")
        val fpsSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, fpsValues)
            setSelection(fpsValues.indexOf(targetFps.toString()).coerceAtLeast(0))
        }
        fpsRow.addView(fpsSpinner)

        ll.addView(confLabel); ll.addView(seek)
        ll.addView(cbMasks); ll.addView(cbOcr); ll.addView(cbScene)
        ll.addView(langRow); ll.addView(fpsRow)

        val oldFps = targetFps
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setView(ScrollView(this).apply { addView(ll) })
            .setPositiveButton(R.string.action_apply) { _, _ ->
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
            .setNegativeButton(R.string.action_close, null)
            .show()
    }

    private fun showJson() {
        val tv = TextView(this).apply {
            text = lastJson.ifEmpty { getString(R.string.json_empty) }
            setTextIsSelectable(true)
            textSize = 10f
            setPadding(24, 16, 24, 16)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.json_title)
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton(R.string.action_close, null)
            .show()
    }

    private fun setStatus(s: String) { handler.post { statusText.text = s } }

    override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown()
        engineExecutor.shutdown()
        // bounded drain so a mid-flight describe()/load() can't outlive the camera teardown
        try {
            if (!analysisExecutor.awaitTermination(2, TimeUnit.SECONDS)) analysisExecutor.shutdownNow()
            engineExecutor.awaitTermination(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            analysisExecutor.shutdownNow()
            engineExecutor.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }
}