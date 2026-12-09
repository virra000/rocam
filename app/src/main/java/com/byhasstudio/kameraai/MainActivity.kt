package com.byhasstudio.kameraai

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

enum class Mode(val label: String, val frames: Int) {
    NORMAL("NORMAL", 1),
    AUTO("AUTO AI", 6),
    MALAM("MALAM", 12),
    POTRET("POTRET", 4)
}

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var zoomRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var zoomSeek: SeekBar
    private lateinit var thumb: ImageView
    private lateinit var btnShutter: View

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var mode = Mode.AUTO

    @Volatile
    private var busy = false
    private var userSeeking = false
    private var lastUri: Uri? = null
    private var updateChecked = false

    private val camExecutor = Executors.newSingleThreadExecutor()
    private val worker = Executors.newSingleThreadExecutor()
    private val netExecutor = Executors.newSingleThreadExecutor()

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else toast("Izin kamera diperlukan agar aplikasi bisa jalan")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        statusText = findViewById(R.id.statusText)
        zoomLabel = findViewById(R.id.zoomLabel)
        zoomRow = findViewById(R.id.zoomRow)
        modeRow = findViewById(R.id.modeRow)
        zoomSeek = findViewById(R.id.zoomSeek)
        thumb = findViewById(R.id.thumb)
        btnShutter = findViewById(R.id.btnShutter)

        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
        findViewById<TextView>(R.id.versionText).text = "Kamera AI v" + BuildConfig.VERSION_NAME

        setupModeChips()
        setupGestures()

        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val zs = camera?.cameraInfo?.zoomState?.value ?: return
                val minR = zs.minZoomRatio
                val maxR = minOf(zs.maxZoomRatio, 20f)
                val ratio = (minR * (maxR / minR).toDouble().pow(progress / 1000.0)).toFloat()
                setZoomRatio(ratio)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
            }
        })

        btnShutter.setOnClickListener { onShutter() }
        findViewById<View>(R.id.btnFlip).setOnClickListener { flip() }
        thumb.setOnClickListener { openLast() }
        findViewById<View>(R.id.btnUpdate).setOnClickListener { checkUpdate(false) }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        camExecutor.shutdown()
        worker.shutdown()
        netExecutor.shutdown()
    }

    // ---------------- UI helpers ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(t: String) {
        runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }
    }

    private fun status(t: String?) {
        runOnUiThread {
            if (t == null) {
                statusText.visibility = View.GONE
            } else {
                statusText.text = t
                statusText.visibility = View.VISIBLE
            }
        }
    }

    private fun makeChip(text: String): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 13f
        tv.setPadding(dp(14), dp(7), dp(14), dp(7))
        tv.setBackgroundResource(R.drawable.chip_bg)
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.setMargins(dp(4), 0, dp(4), 0)
        tv.layoutParams = lp
        tv.setTextColor(Color.WHITE)
        return tv
    }

    private fun styleChip(tv: TextView) {
        tv.setTextColor(if (tv.isSelected) Color.BLACK else Color.WHITE)
    }

    private fun setupModeChips() {
        modeRow.removeAllViews()
        for (m in Mode.values()) {
            val tv = makeChip(m.label)
            tv.isSelected = (m == mode)
            styleChip(tv)
            tv.setOnClickListener {
                if (busy) return@setOnClickListener
                mode = m
                for (i in 0 until modeRow.childCount) {
                    val c = modeRow.getChildAt(i) as TextView
                    c.isSelected = (c === tv)
                    styleChip(c)
                }
            }
            modeRow.addView(tv)
        }
    }

    private fun setupGestures() {
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val zs = camera?.cameraInfo?.zoomState?.value ?: return true
                setZoomRatio(zs.zoomRatio * detector.scaleFactor)
                return true
            }
        })
        previewView.setOnTouchListener { v, ev ->
            scaleDetector.onTouchEvent(ev)
            if (ev.action == MotionEvent.ACTION_UP && !scaleDetector.isInProgress &&
                ev.pointerCount == 1 && (ev.eventTime - ev.downTime) < 300
            ) {
                focusAt(ev.x, ev.y)
                v.performClick()
            }
            true
        }
    }

    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        cam.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
    }

    // ---------------- Kamera ----------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val p = provider ?: return
        val preview = Preview.Builder().build()
        preview.setSurfaceProvider(previewView.surfaceProvider)
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setJpegQuality(98)
            .build()
        imageCapture = capture
        val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        try {
            p.unbindAll()
            val cam = p.bindToLifecycle(this, selector, preview, capture)
            camera = cam
            cam.cameraInfo.zoomState.observe(this) { z ->
                if (z != null) updateZoomUi(z)
            }
            val zs = cam.cameraInfo.zoomState.value
            if (zs != null) setupZoomChips(zs)
        } catch (e: Exception) {
            toast("Kamera gagal dibuka: " + e.message)
            return
        }
        if (!updateChecked) {
            updateChecked = true
            checkUpdate(true)
        }
    }

    private fun flip() {
        if (busy) return
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        bindCamera()
    }

    private fun setZoomRatio(r: Float) {
        val cam = camera ?: return
        val zs = cam.cameraInfo.zoomState.value ?: return
        val v = r.coerceIn(zs.minZoomRatio, minOf(zs.maxZoomRatio, 20f))
        cam.cameraControl.setZoomRatio(v)
    }

    private fun setupZoomChips(zs: ZoomState) {
        zoomRow.removeAllViews()
        for (r in floatArrayOf(0.5f, 1f, 2f, 5f)) {
            if (r < zs.minZoomRatio - 0.01f || r > zs.maxZoomRatio) continue
            val tv = makeChip(if (r < 1f) ".5x" else r.toInt().toString() + "x")
            tv.tag = r
            tv.setOnClickListener { setZoomRatio(r) }
            zoomRow.addView(tv)
        }
    }

    private fun updateZoomUi(z: ZoomState) {
        val minR = z.minZoomRatio
        val maxR = minOf(z.maxZoomRatio, 20f)
        if (!userSeeking) {
            val p = if (maxR > minR) {
                (ln((z.zoomRatio / minR).toDouble()) / ln((maxR / minR).toDouble()) * 1000).toInt()
            } else 0
            zoomSeek.progress = p.coerceIn(0, 1000)
        }
        zoomLabel.text = String.format(Locale.US, "%.1fx", z.zoomRatio)
        for (i in 0 until zoomRow.childCount) {
            val c = zoomRow.getChildAt(i) as TextView
            val t = c.tag as? Float ?: continue
            c.isSelected = abs(t - z.zoomRatio) < 0.15f * t
            styleChip(c)
        }
    }

    // ---------------- Ambil foto ----------------

    private fun captureOne(ic: ImageCapture): Pair<ByteArray, Int>? {
        val latch = CountDownLatch(1)
        var result: Pair<ByteArray, Int>? = null
        runOnUiThread {
            ic.takePicture(camExecutor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    try {
                        val buf = image.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        result = Pair(bytes, image.imageInfo.rotationDegrees)
                    } catch (e: Exception) {
                        result = null
                    } finally {
                        image.close()
                        latch.countDown()
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    latch.countDown()
                }
            })
        }
        latch.await(10, TimeUnit.SECONDS)
        return result
    }

    private fun boostExposure(): Boolean {
        val cam = camera ?: return false
        val st = cam.cameraInfo.exposureState
        if (!st.isExposureCompensationSupported) return false
        val idx = (st.exposureCompensationRange.upper * 0.67f).toInt()
        cam.cameraControl.setExposureCompensationIndex(idx)
        Thread.sleep(900)
        return true
    }

    private fun resetExposure() {
        camera?.cameraControl?.setExposureCompensationIndex(0)
    }

    private fun onShutter() {
        if (busy) return
        val ic = imageCapture ?: return
        val m = mode
        busy = true
        runOnUiThread { btnShutter.alpha = 0.4f }

        worker.execute {
            var boosted = false
            try {
                if (m == Mode.MALAM) boosted = boostExposure()

                val frames = ArrayList<ByteArray>()
                var rotation = 0
                for (i in 0 until m.frames) {
                    status(if (m.frames > 1) "Tahan HP... " + (i + 1) + "/" + m.frames else "Memotret...")
                    val shot = captureOne(ic) ?: continue
                    if (frames.isEmpty()) rotation = shot.second
                    frames.add(shot.first)
                }
                if (boosted) {
                    resetExposure()
                    boosted = false
                }
                if (frames.isEmpty()) {
                    toast("Gagal mengambil foto, coba lagi")
                    return@execute
                }

                var out: Bitmap
                if (m == Mode.NORMAL) {
                    status("Menyimpan...")
                    val single = Stacker.single(frames[0], rotation)
                    if (single == null) {
                        toast("Memori kurang, coba lagi")
                        return@execute
                    }
                    out = single
                } else {
                    status("Memproses AI...")
                    val params = when (m) {
                        Mode.MALAM -> Stacker.MALAM
                        Mode.POTRET -> Stacker.PORTRET
                        else -> Stacker.AUTO
                    }
                    val merged = Stacker.merge(frames, rotation, params) { done, total ->
                        status("Menggabungkan frame $done/$total...")
                    }
                    frames.clear()
                    if (merged == null) {
                        toast("Memori kurang, coba lagi")
                        return@execute
                    }
                    out = merged
                    if (m == Mode.POTRET) {
                        status("Efek potret...")
                        val pb = Portrait.apply(out)
                        if (pb !== out) {
                            out.recycle()
                            out = pb
                        } else if (!Portrait.personFound) {
                            toast("Tidak ada orang terdeteksi, latar tidak diburamkan")
                        }
                    }
                }

                status("Menyimpan...")
                val uri = saveBitmap(out)
                val tw = 160
                val th = maxOf(1, out.height * tw / out.width)
                val tb = Bitmap.createScaledBitmap(out, tw, th, true)
                out.recycle()
                runOnUiThread {
                    lastUri = uri
                    thumb.setImageBitmap(tb)
                }
                if (uri != null) toast("Tersimpan di Galeri (Pictures/KameraAI)") else toast("Gagal menyimpan foto")
            } catch (t: Throwable) {
                toast("Error: " + t.message)
            } finally {
                if (boosted) resetExposure()
                busy = false
                status(null)
                runOnUiThread { btnShutter.alpha = 1f }
            }
        }
    }

    // ---------------- Simpan & galeri ----------------

    private fun saveBitmap(b: Bitmap): Uri? {
        val name = "KameraAI_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val v = ContentValues()
        v.put(MediaStore.Images.Media.DISPLAY_NAME, name)
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/KameraAI")
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return null
        contentResolver.openOutputStream(uri)?.use { b.compress(Bitmap.CompressFormat.JPEG, 96, it) }
        return uri
    }

    private fun openLast() {
        val uri = lastUri ?: return
        try {
            val i = Intent(Intent.ACTION_VIEW)
            i.setDataAndType(uri, "image/jpeg")
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(i)
        } catch (e: Exception) {
            toast("Tidak ada aplikasi galeri")
        }
    }

    // ---------------- Update otomatis ----------------

    private fun checkUpdate(silent: Boolean) {
        val repo = BuildConfig.GH_REPO
        if (repo.isEmpty()) {
            if (!silent) toast("Repo GitHub belum diatur (build lewat GitHub Actions)")
            return
        }
        if (!silent) toast("Memeriksa update...")
        netExecutor.execute {
            val info = try {
                Updater.fetchLatest(repo)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (info == null) {
                    if (!silent) toast("Tidak bisa cek update (cek internet, repo harus publik, dan sudah ada Release)")
                } else if (info.code > BuildConfig.VERSION_CODE) {
                    showUpdateDialog(info)
                } else if (!silent) {
                    toast("Sudah versi terbaru (v" + BuildConfig.VERSION_NAME + ")")
                }
            }
        }
    }

    private fun showUpdateDialog(info: Updater.Info) {
        AlertDialog.Builder(this)
            .setTitle("Update tersedia")
            .setMessage("Versi " + info.name + " siap diunduh.")
            .setPositiveButton("Update sekarang") { _, _ -> startDownload(info) }
            .setNegativeButton("Nanti", null)
            .show()
    }

    private fun startDownload(info: Updater.Info) {
        netExecutor.execute {
            status("Mengunduh update 0%")
            try {
                val f = Updater.download(this, info.apkUrl) { pct -> status("Mengunduh update $pct%") }
                status(null)
                runOnUiThread { Updater.install(this, f) }
            } catch (e: Exception) {
                status(null)
                toast("Gagal mengunduh: " + e.message)
            }
        }
    }
}
