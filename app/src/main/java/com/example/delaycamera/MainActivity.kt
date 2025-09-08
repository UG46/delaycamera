package com.example.delaycamera

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.PermissionChecker
import androidx.lifecycle.lifecycleScope
import com.example.delaycamera.databinding.ActivityMainBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.LinkedList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private var videoCapture: VideoCapture<Recorder>? = null

    private lateinit var cameraExecutor: ExecutorService
    private lateinit var imageAnalysisExecutor: ExecutorService

    private var cameraProvider: ProcessCameraProvider? = null
    private var lensFacing: Int = CameraSelector.LENS_FACING_BACK
    private var currentDelaySeconds = 5
    private var mirrorPreview = false

    private val frameBuffer = LinkedList<Pair<Bitmap, Long>>()
    private val maxBufferSizeSeconds = 35

    private val imageAnalysisJob = SupervisorJob()

    private var lastFrameTimestamp = 0L

    // ローリング録画
    private val SEGMENT_MS = 20_000L
    private data class Segment(
        val file: File,
        val startMs: Long,
        var endMs: Long? = null
    )
    private var currentSeg: Segment? = null
    private var prevSeg: Segment? = null
    private var rollingRecording: Recording? = null

    // 状態管理
    private var isCapturing = false
    private var captureStartMs: Long = 0L
    private var delayReady = false
    private var counterJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.hide()
        binding.backToSettingsButton.bringToFront()


        cameraExecutor = Executors.newSingleThreadExecutor()
        imageAnalysisExecutor = Executors.newSingleThreadExecutor()

        setupUI()

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(
                this, REQUIRED_PERMISSIONS, REQUEST_CODE_PERMISSIONS
            )
        }
    }

    private fun setupUI() {
        // 遅延秒
        val delayOptions = (5..30 step 5).map { "$it 秒" }.toTypedArray()
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, delayOptions)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.delaySpinner.adapter = adapter
        binding.delaySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                currentDelaySeconds = (position + 1) * 5
                Log.d(TAG, "Delay set to: $currentDelaySeconds seconds")
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        binding.delaySpinner.setSelection(0)

        // カメラ切替（設定時のみ反映、開始前に有効）
        binding.cameraSwitch.setOnCheckedChangeListener { _, isChecked ->
            lensFacing = if (isChecked) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            Log.d(TAG, "Camera switched to: ${if (isChecked) "FRONT" else "BACK"}")
            // 設定画面の段階では再バインドだけ
            if (!isCapturing) startCamera()
        }

        binding.mirrorSwitch.setOnCheckedChangeListener { _, isChecked ->
            mirrorPreview = isChecked
            Log.d(TAG, "Mirror preview set to: $isChecked")
        }

        // 撮影開始
        binding.startButton.setOnClickListener {
            if (isCapturing) return@setOnClickListener
            if (!allPermissionsGranted()) {
                Toast.makeText(this, "カメラと音声のパーミッションが必要です。", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            startCapturingFlow()
        }

        // 保存
        binding.saveButton.setOnClickListener { onSavePressed() }

        // 初期表示：設定パネルのみ
        showSettingsPanel(true)
        showPreviewLayer(false)

        binding.backToSettingsButton.setOnClickListener { stopCapturingAndBackToSettings() }


    }

    private fun startCapturingFlow() {
        isCapturing = true
        delayReady = false
        captureStartMs = System.currentTimeMillis()

        // 見た目：プレビュー層へ切り替え（初期はライブのみ＝遅延ImageViewは非表示）
        showSettingsPanel(false)
        showPreviewLayer(true)
        showDelayed(false) // 準備ができるまで遅延は隠す（ライブは内部で常時出ている）

        // ローリング録画開始
        startRollingRecording()

        // カウントアップ開始（遅延到達で止める／数値は残す）
        startCounter()
    }

    private fun startCounter() {
        binding.counterText.visibility = View.VISIBLE
        counterJob?.cancel()
        counterJob = lifecycleScope.launch {
            val needMs = currentDelaySeconds * 1000L
            while (isActive) {
                val elapsed = System.currentTimeMillis() - captureStartMs
                val sec = elapsed.coerceAtLeast(0L) / 100L / 10f // 0.1秒刻み表示
                binding.counterText.text = String.format("%.1f s", sec)
                if (elapsed >= needMs && !delayReady) {
                    delayReady = true
                    // 遅延プレビューを前面に出す（ライブはPiPのまま）
                    showDelayed(true)
                    break
                }
                delay(100L)
            }
        }
    }

    /** 設定パネル表示/非表示 */
    private fun showSettingsPanel(show: Boolean) {
        binding.settingsPanel.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** プレビュー層の可視状態切り替え（開始後に使用） */
    private fun showPreviewLayer(show: Boolean) {
        binding.delayedPreviewImageView.visibility = if (show) View.VISIBLE else View.GONE
        binding.realtimePreviewView.visibility = if (show) View.VISIBLE else View.GONE
        binding.saveButton.visibility = if (show) View.VISIBLE else View.GONE
        binding.counterText.visibility = if (show) View.VISIBLE else View.GONE
        binding.backToSettingsButton.visibility = if (show) View.VISIBLE else View.GONE  // ★これ大事
    }


    /** 遅延プレビューの表示切替（準備できるまで false、準備できたら true） */
    private fun showDelayed(show: Boolean) {
        binding.delayedPreviewImageView.visibility = if (show) View.VISIBLE else View.GONE
        // ライブは常に小窓で出しておく（バインド済）
        binding.realtimePreviewView.visibility = View.VISIBLE
    }

    // ========== Camera ==========
    private fun startCamera() {
        Log.d(TAG, "Attempting to start camera...")
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            try {
                cameraProvider = cameraProviderFuture.get()
                lensFacing = if (binding.cameraSwitch.isChecked)
                    CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
                bindCameraUseCases()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get camera provider", e)
                Toast.makeText(this, "カメラプロバイダーの取得に失敗: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCameraUseCases() {
        val currentCameraProvider = cameraProvider ?: run {
            Log.e(TAG, "Camera provider not available.")
            Toast.makeText(this, "カメラプロバイダーが利用できません。", Toast.LENGTH_SHORT).show()
            return
        }

        val targetResolution = Size(1280, 720)

        val preview = Preview.Builder()
            .setTargetResolution(targetResolution)
            .build()
            .also { it.setSurfaceProvider(binding.realtimePreviewView.surfaceProvider) }

        val imageAnalyzer = ImageAnalysis.Builder()
            .setTargetResolution(targetResolution)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also {
                it.setAnalyzer(imageAnalysisExecutor, LuminosityAnalyzer(this) { bitmap ->
                    runOnUiThread {
                        addFrameToBufferAndMaybeDisplay(bitmap)
                    }
                })
            }

        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(
                    Quality.HD,
                    FallbackStrategy.higherQualityOrLowerThan(Quality.SD)
                )
            )
            .build()
        videoCapture = VideoCapture.withOutput(recorder)

        val cameraSelector = CameraSelector.Builder().requireLensFacing(lensFacing).build()

        try {
            currentCameraProvider.unbindAll()
            currentCameraProvider.bindToLifecycle(
                this, cameraSelector, preview, imageAnalyzer, videoCapture
            )
            Log.d(TAG, "Camera Use Cases Bound.")

        } catch (exc: Exception) {
            Log.e(TAG, "Use case binding failed", exc)
            Toast.makeText(this, "カメラのバインドに失敗: ${exc.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private class LuminosityAnalyzer(
        private val context: Context,
        private val listener: (Bitmap) -> Unit
    ) : ImageAnalysis.Analyzer {
        private val yuvToRgbConverter = YuvToRgbConverter(context)
        private var reusableBitmap: Bitmap? = null

        @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
        override fun analyze(imageProxy: ImageProxy) {
            val image = imageProxy.image ?: run { imageProxy.close(); return }
            if (image.format != android.graphics.ImageFormat.YUV_420_888) {
                Log.e(TAG, "Unexpected image format: ${image.format}, expected YUV_420_888")
                imageProxy.close(); return
            }
            val rotationDegrees = imageProxy.imageInfo.rotationDegrees
            if (reusableBitmap == null ||
                reusableBitmap?.width != imageProxy.width ||
                reusableBitmap?.height != imageProxy.height) {
                reusableBitmap?.recycle()
                reusableBitmap = Bitmap.createBitmap(imageProxy.width, imageProxy.height, Bitmap.Config.ARGB_8888)
            }
            val targetBitmap = reusableBitmap ?: run { imageProxy.close(); return }
            try {
                yuvToRgbConverter.yuvToRgb(imageProxy, targetBitmap)
                val finalBitmap =
                    if (rotationDegrees != 0) {
                        val m = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                        Bitmap.createBitmap(targetBitmap, 0, 0, targetBitmap.width, targetBitmap.height, m, true)
                    } else targetBitmap
                listener(finalBitmap)
            } catch (e: Exception) {
                Log.e(TAG, "YUV->RGB error", e)
            } finally {
                imageProxy.close()
            }
        }
    }

    // 遅延の表示は「開始後 & delayReady=true のときだけ」
    private fun addFrameToBufferAndMaybeDisplay(newBitmap: Bitmap) {
        if (!isCapturing) return

        val currentTime = System.currentTimeMillis()
        lastFrameTimestamp = currentTime

        val bitmapToBuffer =
            if (!newBitmap.isRecycled) {
                val config = newBitmap.config ?: Bitmap.Config.ARGB_8888
                newBitmap.copy(config, true)
            } else return

        synchronized(frameBuffer) {
            frameBuffer.add(Pair(bitmapToBuffer, currentTime))
            val maxBufferTimeMillis = maxBufferSizeSeconds * 1000L
            while (frameBuffer.isNotEmpty() && (currentTime - frameBuffer.first.second > maxBufferTimeMillis)) {
                val removedPair = frameBuffer.removeFirst()
                // recycle するならここで
            }
        }

        if (delayReady) displayDelayedFrame()
    }

    private fun displayDelayedFrame() {
        val targetTime = System.currentTimeMillis() - (currentDelaySeconds * 1000L)
        var bitmapToShow: Bitmap? = null

        synchronized(frameBuffer) {
            val candidate = frameBuffer.filter { it.second <= targetTime }.maxByOrNull { it.second }
            if (candidate != null) bitmapToShow = candidate.first
        }

        bitmapToShow?.let { bmp ->
            if (!bmp.isRecycled) {
                val display = if (mirrorPreview) {
                    val m = Matrix().apply { postScale(-1f, 1f, bmp.width / 2f, bmp.height / 2f) }
                    Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                } else bmp
                binding.delayedPreviewImageView.setImageBitmap(display)
            }
        }
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }

    // ====== ローリング録画 ======

    private fun startRollingRecording() {
        val vc = videoCapture ?: return

        rollingRecording?.stop()
        rollingRecording = null
        currentSeg = null
        prevSeg = null

        startNewSegment(vc)

        // 自動ローテーション
        lifecycleScope.launch {
            while (isCapturing) {
                delay(SEGMENT_MS)
                rotateSegment(vc)
            }
        }
    }

    private fun startNewSegment(vc: VideoCapture<Recorder>) {
        val f = File(cacheDir, "roll_${System.currentTimeMillis()}.mp4")
        val out = FileOutputOptions.Builder(f).build()
        val segStart = System.currentTimeMillis()

        var newRec: Recording? = null
        newRec = vc.output
            .prepareRecording(this, out)
            .apply {
                if (PermissionChecker.checkSelfPermission(
                        this@MainActivity, Manifest.permission.RECORD_AUDIO
                    ) == PermissionChecker.PERMISSION_GRANTED
                ) withAudioEnabled()
            }
            .start(ContextCompat.getMainExecutor(this)) { ev ->
                when (ev) {
                    is VideoRecordEvent.Start -> {
                        currentSeg = Segment(file = f, startMs = segStart)
                        rollingRecording = newRec
                        Log.d(TAG, "Segment start: ${f.name}")
                    }
                    is VideoRecordEvent.Finalize -> {
                        currentSeg?.let { seg ->
                            if (seg.file == f) {
                                seg.endMs = System.currentTimeMillis()
                                Log.d(TAG, "Segment finalize: ${f.name}")
                            }
                        }
                    }
                    else -> {}
                }
            }
    }

    private fun rotateSegment(vc: VideoCapture<Recorder>) {
        val cur = rollingRecording ?: return
        val curSeg = currentSeg ?: return

        cur.stop()
        rollingRecording = null

        prevSeg?.let { old -> if (old.file.exists()) old.file.delete() }
        prevSeg = curSeg

        startNewSegment(vc)
    }

    // ====== 保存（過去を切り出し） ======

    private fun onSavePressed() {
        if (!isCapturing) {
            Toast.makeText(this, "撮影を開始してください。", Toast.LENGTH_SHORT).show()
            return
        }

        val endMs = System.currentTimeMillis()
        val needMs = (currentDelaySeconds + 5) * 1000L
        val startMs = endMs - needMs

        val c = currentSeg
        val p = prevSeg
        if (c == null) {
            Toast.makeText(this, "録画バッファ未準備です。", Toast.LENGTH_SHORT).show()
            return
        }

        val cStart = c.startMs
        val hasPrev = p != null && p.endMs != null
        val pStart = p?.startMs ?: 0L

        if (startMs >= cStart) {
            trimOne(c.file, cStart, startMs, endMs) { uri, err -> handleSaveResult(uri, err) }
            return
        }
        if (hasPrev && startMs >= pStart) {
            trimConcatTwo(
                firstFile = p!!.file, firstSegStartMs = p.startMs,
                secondFile = c.file, secondSegStartMs = cStart,
                rangeStartMs = startMs, rangeEndMs = endMs
            ) { uri, err -> handleSaveResult(uri, err) }
            return
        }
        Toast.makeText(this, "まだ十分な過去バッファがありません。少し待ってください。", Toast.LENGTH_LONG).show()
    }

    private fun handleSaveResult(uri: Uri?, error: Throwable?) {
        if (error == null && uri != null) {
            Toast.makeText(this, "動画保存成功: $uri", Toast.LENGTH_LONG).show()
            Log.d(TAG, "Saved: $uri")
        } else {
            Log.e(TAG, "保存失敗", error)
            Toast.makeText(this, "動画保存失敗: ${error?.localizedMessage ?: "unknown"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun trimOne(
        srcFile: File,
        segStartMs: Long,
        rangeStartMs: Long,
        rangeEndMs: Long,
        cb: (Uri?, Throwable?) -> Unit
    ) {
        try {
            val outUri = createOutputUri()
            contentResolver.openFileDescriptor(outUri, "w")!!.use { pfd ->
                doTrimMux(
                    filesWithStarts = listOf(srcFile to segStartMs),
                    rangeStartMs = rangeStartMs,
                    rangeEndMs = rangeEndMs,
                    outFd = pfd.fileDescriptor
                )
            }
            cb(outUri, null)
        } catch (t: Throwable) {
            cb(null, t)
        }
    }

    private fun trimConcatTwo(
        firstFile: File,
        firstSegStartMs: Long,
        secondFile: File,
        secondSegStartMs: Long,
        rangeStartMs: Long,
        rangeEndMs: Long,
        cb: (Uri?, Throwable?) -> Unit
    ) {
        try {
            val outUri = createOutputUri()
            contentResolver.openFileDescriptor(outUri, "w")!!.use { pfd ->
                doTrimMux(
                    filesWithStarts = listOf(
                        firstFile to firstSegStartMs,
                        secondFile to secondSegStartMs
                    ),
                    rangeStartMs = rangeStartMs,
                    rangeEndMs = rangeEndMs,
                    outFd = pfd.fileDescriptor
                )
            }
            cb(outUri, null)
        } catch (t: Throwable) {
            cb(null, t)
        }
    }

    private fun createOutputUri(): Uri {
        val name = "DancePractice-${System.currentTimeMillis()}.mp4"
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/DelayCameraApp")
            }
        }
        return contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)!!
    }

    private fun doTrimMux(
        filesWithStarts: List<Pair<File, Long>>,
        rangeStartMs: Long,
        rangeEndMs: Long,
        outFd: FileDescriptor
    ) {
        require(rangeEndMs > rangeStartMs) { "Invalid trim range" }
        require(filesWithStarts.isNotEmpty())

        val muxer = MediaMuxer(outFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val buffer = ByteBuffer.allocate(1 * 1024 * 1024)
        val bufferInfo = MediaCodec.BufferInfo()

        var videoTrackOut = -1
        var audioTrackOut = -1
        var started = false

        var concatTimeOffsetUs = 0L
        var totalWrittenUs = 0L

        filesWithStarts.forEachIndexed { index, (file, segStartMs) ->
            val extractor = MediaExtractor()
            extractor.setDataSource(file.absolutePath)

            val (videoIn, audioIn) = selectTracks(extractor)

            if (index == 0) {
                if (videoIn != -1) videoTrackOut = muxer.addTrack(extractor.getTrackFormat(videoIn))
                if (audioIn != -1) audioTrackOut = muxer.addTrack(extractor.getTrackFormat(audioIn))
                muxer.start(); started = true
            } else {
                if (videoIn != -1 && videoTrackOut == -1) {
                    videoTrackOut = muxer.addTrack(extractor.getTrackFormat(videoIn))
                    if (!started) { muxer.start(); started = true }
                }
                if (audioIn != -1 && audioTrackOut == -1) {
                    audioTrackOut = muxer.addTrack(extractor.getTrackFormat(audioIn))
                    if (!started) { muxer.start(); started = true }
                }
            }

            val desiredStartUs = ((rangeStartMs - segStartMs).coerceAtLeast(0L)) * 1000L
            val desiredEndUs   = ((rangeEndMs   - segStartMs).coerceAtLeast(0L)) * 1000L
            if (desiredEndUs <= 0L) {
                extractor.release(); return@forEachIndexed
            }

            if (videoIn != -1) extractor.selectTrack(videoIn)
            if (audioIn != -1) extractor.selectTrack(audioIn)
            extractor.seekTo(desiredStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            while (true) {
                val track = extractor.sampleTrackIndex
                if (track == -1) break
                val ptsUs = extractor.sampleTime
                if (ptsUs < 0) break
                if (ptsUs > desiredEndUs) break
                if (ptsUs < desiredStartUs) { extractor.advance(); continue }

                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size <= 0) { extractor.advance(); continue }

                bufferInfo.offset = 0
                bufferInfo.size = size
                bufferInfo.presentationTimeUs = (ptsUs - desiredStartUs) + concatTimeOffsetUs

                // Extractor → Codec flags マッピング
                val sampleFlags = extractor.sampleFlags
                var codecFlags = 0
                if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                }
                if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                    codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                }
                bufferInfo.flags = codecFlags

                if (track == videoIn && videoTrackOut != -1) {
                    muxer.writeSampleData(videoTrackOut, buffer, bufferInfo)
                } else if (track == audioIn && audioTrackOut != -1) {
                    muxer.writeSampleData(audioTrackOut, buffer, bufferInfo)
                }

                extractor.advance()
                totalWrittenUs = maxOf(totalWrittenUs, bufferInfo.presentationTimeUs)
            }

            concatTimeOffsetUs = totalWrittenUs + 1000L
            extractor.release()
        }

        muxer.stop()
        muxer.release()
    }

    private fun selectTracks(extractor: MediaExtractor): Pair<Int, Int> {
        var videoIndex = -1
        var audioIndex = -1
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && videoIndex == -1) videoIndex = i
            if (mime.startsWith("audio/") && audioIndex == -1) audioIndex = i
        }
        return videoIndex to audioIndex
    }

    private fun stopCapturingAndBackToSettings() {
        // カウンタ停止
        counterJob?.cancel()
        counterJob = null

        // 録画停止＆セグメント掃除
        isCapturing = false
        delayReady = false

        rollingRecording?.stop()
        rollingRecording = null

        // セグメントファイルは消しておく（残したいならコメントアウト）
        prevSeg?.file?.takeIf { it.exists() }?.delete()
        currentSeg?.file?.takeIf { it.exists() }?.delete()
        prevSeg = null
        currentSeg = null

        // 遅延イメージ＆バッファをクリア
        binding.delayedPreviewImageView.setImageDrawable(null)
        synchronized(frameBuffer) { frameBuffer.clear() }

        // 画面戻し
        showPreviewLayer(false)
        showSettingsPanel(true)
    }


    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        imageAnalysisExecutor.shutdown()
        imageAnalysisJob.cancel()
        counterJob?.cancel()

        synchronized(frameBuffer) {
            frameBuffer.forEach { if (!it.first.isRecycled) { /* recycle if needed */ } }
            frameBuffer.clear()
        }
        rollingRecording?.stop()
        rollingRecording = null
    }

    companion object {
        private const val TAG = "DelayCameraApp"
        private const val REQUEST_CODE_PERMISSIONS = 10
        private val REQUIRED_PERMISSIONS =
            mutableListOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO
            ).apply {
                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                    add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }.toTypedArray()
    }
}
