package com.custom.motioncamera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.util.Size
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.custom.motioncamera.databinding.ActivityMainBinding
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private lateinit var cameraExecutor: ExecutorService

    @Volatile private var isCapturing = false

    private class EncodedFrame(
        val data: ByteArray,
        val flags: Int,
        val presentationTimeUs: Long
    )

    private val ringBuffer = ConcurrentLinkedDeque<EncodedFrame>()
    private var videoEncoder: MediaCodec? = null
    private var outputFormat: MediaFormat? = null
    private val bufferDurationUs = 1_500_000L

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions[Manifest.permission.CAMERA] == true) {
            startCamera()
        } else {
            Toast.makeText(this, "Cần cấp quyền Camera để sử dụng!", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
        }

        binding.btnCapture.setOnClickListener {
            if (!isCapturing) {
                captureFullLivePhoto()
            }
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            val cameraProvider: ProcessCameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(binding.viewFinder.surfaceProvider)
            }

            val maxResolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build()

            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(maxResolutionSelector)
                .build()

            val analysisResolution = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1280, 720),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()

            imageAnalysis = ImageAnalysis.Builder()
                .setResolutionSelector(analysisResolution)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()

            setupVideoEncoder(1280, 720)

            imageAnalysis?.setAnalyzer(cameraExecutor) { imageProxy ->
                encodeFrameToRingBuffer(imageProxy)
                imageProxy.close()
            }

            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this, cameraSelector, preview, imageCapture, imageAnalysis
                )
            } catch (exc: Exception) {
                Toast.makeText(this, "Lỗi camera: ${exc.message}", Toast.LENGTH_SHORT).show()
            }

        }, ContextCompat.getMainExecutor(this))
    }

    private fun setupVideoEncoder(width: Int, height: Int) {
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun encodeFrameToRingBuffer(image: ImageProxy) {
        val encoder = videoEncoder ?: return
        try {
            val inputBufferIndex = encoder.dequeueInputBuffer(0)
            if (inputBufferIndex >= 0) {
                val inputBuffer = encoder.getInputBuffer(inputBufferIndex) ?: return
                inputBuffer.clear()

                val yPlane = image.planes[0].buffer
                val uPlane = image.planes[1].buffer
                val vPlane = image.planes[2].buffer

                val ySize = yPlane.remaining()
                val uSize = uPlane.remaining()
                val vSize = vPlane.remaining()

                if (inputBuffer.capacity() >= ySize + uSize + vSize) {
                    inputBuffer.put(yPlane)
                    inputBuffer.put(vPlane)
                    inputBuffer.put(uPlane)
                    val ptsUs = image.imageInfo.timestamp / 1000L
                    encoder.queueInputBuffer(inputBufferIndex, 0, ySize + uSize + vSize, ptsUs, 0)
                }
            }

            val bufferInfo = MediaCodec.BufferInfo()
            var outputBufferIndex = encoder.dequeueOutputBuffer(bufferInfo, 0)
            while (outputBufferIndex >= 0) {
                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    outputFormat = encoder.outputFormat
                } else if (bufferInfo.size > 0) {
                    val outBuffer = encoder.getOutputBuffer(outputBufferIndex)
                    if (outBuffer != null) {
                        outBuffer.position(bufferInfo.offset)
                        outBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        val bytes = ByteArray(bufferInfo.size)
                        outBuffer.get(bytes)

                        val frame = EncodedFrame(bytes, bufferInfo.flags, bufferInfo.presentationTimeUs)
                        ringBuffer.addLast(frame)

                        val maxKeepUs = if (isCapturing) 3_200_000L else bufferDurationUs
                        while (ringBuffer.isNotEmpty() &&
                            (frame.presentationTimeUs - ringBuffer.first.presentationTimeUs) > maxKeepUs
                        ) {
                            ringBuffer.removeFirst()
                        }
                    }
                }
                encoder.releaseOutputBuffer(outputBufferIndex, false)
                outputBufferIndex = encoder.dequeueOutputBuffer(bufferInfo, 0)
            }
        } catch (_: Exception) {
        }
    }

    private fun captureFullLivePhoto() {
        val imgCap = imageCapture ?: return
        isCapturing = true
        binding.tvStatus.text = "ĐANG GHI LIVE PHOTO (3S)..."

        val tempPhotoFile = File(cacheDir, "temp_photo_${System.currentTimeMillis()}.jpg")
        val tempVideoFile = File(cacheDir, "temp_video_${System.currentTimeMillis()}.mp4")
        val photoOutputOptions = ImageCapture.OutputFileOptions.Builder(tempPhotoFile).build()

        imgCap.takePicture(
            photoOutputOptions,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onError(exc: ImageCaptureException) {
                    isCapturing = false
                    binding.tvStatus.text = "LIVE PHOTO: BẬT (3S)"
                }

                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    binding.viewFinder.postDelayed({
                        cameraExecutor.execute {
                            val snapshotFrames = ringBuffer.toTypedArray()
                            if (writeFramesToMp4(snapshotFrames, tempVideoFile)) {
                                saveMergedMotionPhoto(tempPhotoFile, tempVideoFile)
                            } else {
                                cleanupTempFiles(tempPhotoFile, tempVideoFile)
                                runOnUiThread {
                                    isCapturing = false
                                    binding.tvStatus.text = "LIVE PHOTO: BẬT (3S)"
                                    Toast.makeText(this@MainActivity, "Chưa đủ dữ liệu đệm, thử lại!", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }, 1500L)
                }
            }
        )
    }

    private fun writeFramesToMp4(frames: Array<EncodedFrame>, outFile: File): Boolean {
        val format = outputFormat ?: videoEncoder?.outputFormat ?: return false
        if (frames.size < 10) return false

        val foundKey = frames.indexOfFirst { (it.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 }
        val startIndex = if (foundKey != -1 && foundKey < frames.size - 5) foundKey else 0

        var muxer: MediaMuxer? = null
        return try {
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(90)
            val trackIndex = muxer.addTrack(format)
            muxer.start()

            val basePts = frames[startIndex].presentationTimeUs
            val info = MediaCodec.BufferInfo()

            for (i in startIndex until frames.size) {
                val frame = frames[i]
                info.offset = 0
                info.size = frame.data.size
                info.flags = frame.flags
                info.presentationTimeUs = (frame.presentationTimeUs - basePts).coerceAtLeast(0L)
                muxer.writeSampleData(trackIndex, ByteBuffer.wrap(frame.data), info)
            }
            true
        } catch (e: Exception) {
            false
        } finally {
            try {
                muxer?.stop()
                muxer?.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun saveMergedMotionPhoto(photoFile: File, videoFile: File) {
        try {
            val photoBytes = photoFile.readBytes()
            val videoBytes = videoFile.readBytes()
            val videoSize = videoBytes.size

            val templateB64 = "PHg6eG1wbWV0YSB4bWxuczp4PSJhZG9iZTpuczptZXRhLyI+PHJkZjpSREYgeG1sbnM6cmRmPSJodHRwOi8vd3d3LnczLm9yZy8xOTk5LzAyLzIyLXJkZi1zeW50YXgtbnMjIj48cmRmOkRlc2NyaXB0aW9uIHJkZjphYm91dD0iIiB4bWxuczpHQ2FtZXJhPSJodHRwOi8vbnMuZ29vZ2xlLmNvbS9waG90b3MvMS4wL2NhbWVyYS8iIEdDYW1lcmE6TW90aW9uUGhvdG89IjEiIEdDYW1lcmE6TW90aW9uUGhvdG9WZXJzaW9uPSIxIiBHQ2FtZXJhOk1vdGlvblBob3RvUHJlc2VudGF0aW9uVGltZXN0YW1wVXM9IjE1MDAwMDAiIEdDYW1lcmE6TWljcm9WaWRlbz0iMSIgR0NhbWVyYTpNaWNyb1ZpZGVvVmVyc2lvbj0iMSIgR0NhbWVyYTpNaWNyb1ZpZGVvT2Zmc2V0PSJTSVpFX1BMQUNFSE9MREVSFiIgR0NhbWVyYTpNaWNyb1ZpZGVvUHJlc2VudGF0aW9uVGltZXN0YW1wVXM9IjE1MDAwMDAiLz48L3JkZjpSREY+PC94OnhtcG1ldGE+"
            val rawXml = String(Base64.decode(templateB64, Base64.DEFAULT), Charsets.UTF_8)
                .replace("SIZE_PLACEHOLDER\u0016", videoSize.toString())

            val xmpHeader = rawXml.toByteArray(Charsets.UTF_8)
            val namespaceBytes = Base64.decode("aHR0cDovL25zLmFkb2JlLmNvbS94YXAvMS4wLwA=", Base64.DEFAULT)
            val xmpSegmentLength = xmpHeader.size + namespaceBytes.size + 2

            val fileName = "IMG_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())}.jpg"
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera")
            }

            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, contentValues)
            uri?.let {
                contentResolver.openOutputStream(it)?.use { out ->
                    out.write(photoBytes, 0, 2)
                    out.write(0xFF)
                    out.write(0xE1)
                    out.write((xmpSegmentLength shr 8) and 0xFF)
                    out.write(xmpSegmentLength and 0xFF)
                    out.write(namespaceBytes)
                    out.write(xmpHeader)
                    out.write(photoBytes, 2, photoBytes.size - 2)
                    out.write(videoBytes)
                }
            }

            runOnUiThread {
                Toast.makeText(this, "Đã lưu Live Photo 3 giây!", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(this, "Lỗi lưu file: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        } finally {
            cleanupTempFiles(photoFile, videoFile)
            runOnUiThread {
                isCapturing = false
                binding.tvStatus.text = "LIVE PHOTO: BẬT (3S)"
            }
        }
    }

    private fun cleanupTempFiles(vararg files: File) {
        files.forEach { if (it.exists()) it.delete() }
    }

    private fun allPermissionsGranted() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED

    override fun onPause() {
        super.onPause()
        ringBuffer.clear()
    }

    override fun onDestroy() {
        super.onDestroy()
        ringBuffer.clear()
        try {
            videoEncoder?.stop()
            videoEncoder?.release()
        } catch (_: Exception) {
        }
        cameraExecutor.shutdown()
    }
}
