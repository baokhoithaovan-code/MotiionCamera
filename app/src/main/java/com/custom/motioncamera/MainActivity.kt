package com.custom.motioncamera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.core.content.ContextCompat
import com.custom.motioncamera.databinding.ActivityMainBinding
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private lateinit var cameraExecutor: ExecutorService

    @Volatile private var isCapturing = false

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
            permissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }

        binding.btnCapture.setOnClickListener {
            if (!isCapturing) {
                captureReliableLivePhoto()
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

            // 1. Ảnh tĩnh độ phân giải tối đa của cảm biến
            val maxResolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build()

            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(maxResolutionSelector)
                .build()

            // 2. VideoCapture chính chủ CameraX (Tự động xuất MP4 chuẩn 100%, có tiếng, đúng chiều dọc)
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.HD))
                .build()
            videoCapture = VideoCapture.withOutput(recorder)

            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this, cameraSelector, preview, imageCapture, videoCapture
                )
            } catch (exc: Exception) {
                Toast.makeText(this, "Lỗi camera: ${exc.message}", Toast.LENGTH_SHORT).show()
            }

        }, ContextCompat.getMainExecutor(this))
    }

    private fun captureReliableLivePhoto() {
        val imgCap = imageCapture ?: return
        val vidCap = videoCapture ?: return

        isCapturing = true
        binding.tvStatus.text = "ĐANG QUAY LIVE PHOTO..."

        val tempPhotoFile = File(cacheDir, "temp_photo_${System.currentTimeMillis()}.jpg")
        val tempVideoFile = File(cacheDir, "temp_video_${System.currentTimeMillis()}.mp4")

        val fileOutputOptions = FileOutputOptions.Builder(tempVideoFile).build()
        var activeRecording: Recording? = null

        val recordingBuilder = vidCap.output.prepareRecording(this, fileOutputOptions)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            recordingBuilder.withAudioEnabled()
        }

        // Bắt đầu quay video MP4 chuẩn trước, sau 0.3s chụp ảnh tĩnh và quay thêm 2.2s (Tổng 2.5s có tiếng)
        activeRecording = recordingBuilder.start(ContextCompat.getMainExecutor(this)) { recordEvent ->
            when (recordEvent) {
                is VideoRecordEvent.Start -> {
                    // Chụp ảnh tĩnh ở giây thứ 0.3
                    binding.viewFinder.postDelayed({
                        val photoOptions = ImageCapture.OutputFileOptions.Builder(tempPhotoFile).build()
                        imgCap.takePicture(
                            photoOptions,
                            ContextCompat.getMainExecutor(this),
                            object : ImageCapture.OnImageSavedCallback {
                                override fun onError(exc: ImageCaptureException) {
                                    activeRecording?.stop()
                                }
                                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                                    // Đợi thêm 2.2 giây nữa rồi dừng quay video
                                    binding.viewFinder.postDelayed({
                                        activeRecording?.stop()
                                    }, 2200L)
                                }
                            }
                        )
                    }, 300L)
                }

                is VideoRecordEvent.Finalize -> {
                    if (!recordEvent.hasError() && tempPhotoFile.exists() && tempVideoFile.exists() && tempVideoFile.length() > 1000) {
                        cameraExecutor.execute {
                            saveValidMotionPhoto(tempPhotoFile, tempVideoFile)
                        }
                    } else {
                        cleanupTempFiles(tempPhotoFile, tempVideoFile)
                        runOnUiThread {
                            isCapturing = false
                            binding.tvStatus.text = "LIVE PHOTO: BẬT"
                            Toast.makeText(this, "Lỗi quay video đệm!", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
    }

    private fun saveValidMotionPhoto(photoFile: File, videoFile: File) {
        try {
            val photoBytes = photoFile.readBytes()
            val videoBytes = videoFile.readBytes()
            val videoSize = videoBytes.size

            // Khai báo chính xác độ dài videoSize (không cộng thêm byte rác làm hỏng MP4)
            val templateB64 = "PHg6eG1wbWV0YSB4bWxuczp4PSJhZG9iZTpuczptZXRhLyI+PHJkZjpSREYgeG1sbnM6cmRmPSJodHRwOi8vd3d3LnczLm9yZy8xOTk5LzAyLzIyLXJkZi1zeW50YXgtbnMjIj48cmRmOkRlc2NyaXB0aW9uIHJkZjphYm91dD0iIiB4bWxuczpHQ2FtZXJhPSJodHRwOi8vbnMuZ29vZ2xlLmNvbS9waG90b3MvMS4wL2NhbWVyYS8iIHhtbG5zOkNvbnRhaW5lcj0iaHR0cDovL25zLmdvb2dsZS5jb20vcGhvdG9zLzEuMC9jb250YWluZXIvIiB4bWxuczpJdGVtPSJodHRwOi8vbnMuZ29vZ2xlLmNvbS9waG90b3MvMS4wL2NvbnRhaW5lci9pdGVtLyIgR0NhbWVyYTpNb3Rpb25QaG90bz0iMSIgR0NhbWVyYTpNb3Rpb25QaG90b1ZlcnNpb249IjEiIEdDYW1lcmE6TW90aW9uUGhvdG9QcmVzZW50YXRpb21UaW1lc3RhbXBVcz0iMzAwMDAwIj48Q29udGFpbmVyOkRpcmVjdG9yeT48cmRmOlNlcT48cmRmOmxpIHJkZjpwYXJzZVR5cGU9IlJlc291cmNlIj48Q29udGFpbmVyOkl0ZW0gSXRlbTpNaW1lPSJpbWFnZS9qcGVnIiBJdGVtOlNlbWFudGljPSJQcmltYXJ5Ii8+PC9yZGY6bGk+PHJkZjpsaSByZGY6cGFyc2VUeXBlPSJSZXNvdXJjZSI+PENvbnRhaW5lcjpJdGVtIEl0ZW06TWltZT0idmlkZW8vbXA0IiBJdGVtOlNlbWFudGljPSJNb3Rpb25QaG90byIgSXRlbTpMZW5ndGg9IlNJWkVfUExBQ0VIT0xERVIWIiBJdGVtOlBhZGRpbmc9IjAiLz48L3JkZjpsaT48L3JkZjpTZXE+PC9Db250YWluZXI6RGlyZWN0b3J5PjwvcmRmOkRlc2NyaXB0aW9uPjwvcmRmOlJERj48L3g6eG1wbWV0YT4="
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
                    // Nối duy nhất luồng videoBytes thuần túy vào cuối file (không thêm byte rác ở sau)
                    out.write(videoBytes)
                }
            }

            runOnUiThread {
                Toast.makeText(this, "Xong! Đã lưu Live Photo (${videoSize / 1024}KB)", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(this, "Lỗi lưu file: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        } finally {
            cleanupTempFiles(photoFile, videoFile)
            runOnUiThread {
                isCapturing = false
                binding.tvStatus.text = "LIVE PHOTO: BẬT"
            }
        }
    }

    private fun cleanupTempFiles(vararg files: File) {
        files.forEach { if (it.exists()) it.delete() }
    }

    private fun allPermissionsGranted() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
