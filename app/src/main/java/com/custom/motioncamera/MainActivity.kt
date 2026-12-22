package com.custom.motioncamera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.MediaStore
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
    private var isCapturing = false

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
                captureMotionPhoto()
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

            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.FHD))
                .build()
            videoCapture = VideoCapture.withOutput(recorder)

            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this, cameraSelector, preview, imageCapture, videoCapture
                )
            } catch (exc: Exception) {
                Toast.makeText(this, "Lỗi khởi động camera: ${exc.message}", Toast.LENGTH_SHORT).show()
            }

        }, ContextCompat.getMainExecutor(this))
    }

    private fun captureMotionPhoto() {
        val imgCap = imageCapture ?: return
        val vidCap = videoCapture ?: return

        isCapturing = true
        binding.tvStatus.text = "ĐANG LƯU LIVE PHOTO..."

        val tempPhotoFile = File(cacheDir, "temp_photo_${System.currentTimeMillis()}.jpg")
        val tempVideoFile = File(cacheDir, "temp_video_${System.currentTimeMillis()}.mp4")

        val photoOutputOptions = ImageCapture.OutputFileOptions.Builder(tempPhotoFile).build()

        imgCap.takePicture(
            photoOutputOptions,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onError(exc: ImageCaptureException) {
                    isCapturing = false
                    binding.tvStatus.text = "LIVE PHOTO: BẬT"
                    Toast.makeText(baseContext, "Lỗi chụp ảnh: ${exc.message}", Toast.LENGTH_SHORT).show()
                }

                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    recordShortMotionClip(vidCap, tempPhotoFile, tempVideoFile)
                }
            }
        )
    }

    private fun recordShortMotionClip(
        vidCap: VideoCapture<Recorder>,
        photoFile: File,
        videoFile: File
    ) {
        val fileOutputOptions = FileOutputOptions.Builder(videoFile).build()
        var activeRecording: Recording? = null

        val recordingBuilder = vidCap.output.prepareRecording(this, fileOutputOptions)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            recordingBuilder.withAudioEnabled()
        }

        activeRecording = recordingBuilder.start(ContextCompat.getMainExecutor(this)) { recordEvent ->
            when (recordEvent) {
                is VideoRecordEvent.Start -> {
                    binding.viewFinder.postDelayed({
                        activeRecording?.stop()
                    }, 2000L)
                }
                is VideoRecordEvent.Finalize -> {
                    if (!recordEvent.hasError()) {
                        cameraExecutor.execute {
                            saveMergedMotionPhoto(photoFile, videoFile)
                        }
                    } else {
                        cleanupTempFiles(photoFile, videoFile)
                        runOnUiThread {
                            isCapturing = false
                            binding.tvStatus.text = "LIVE PHOTO: BẬT"
                        }
                    }
                }
            }
        }
    }

    private fun saveMergedMotionPhoto(photoFile: File, videoFile: File) {
        try {
            val photoBytes = photoFile.readBytes()
            val videoBytes = videoFile.readBytes()
            val videoSize = videoBytes.size

            val xmpHeader = """
                <?xpacket begin="﻿" id="W5M0MpCehiHzreSzNTczkc9d"?>
                <x:xmpmeta xmlns:x="adobe:ns:meta/">
                 <rdf:RDF xmlns:rdf="http://w3.org">
                  <rdf:Description rdf:about=""
                    xmlns:GCamera="http://google.com"
                    GCamera:MotionPhoto="1"
                    GCamera:MotionPhotoVersion="1"
                    GCamera:MotionPhotoPresentationTimestampUs="0"
                    GCamera:MicroVideo="1"
                    GCamera:MicroVideoVersion="1"
                    GCamera:MicroVideoOffset="$videoSize"
                    GCamera:MicroVideoPresentationTimestampUs="0"/>
                 </rdf:RDF>
                </x:xmpmeta>
                <?xpacket end="w"?>
            """.trimIndent().toByteArray(Charsets.UTF_8)

            val namespaceBytes = "http://adobe.com".toByteArray(Charsets.UTF_8)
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
                Toast.makeText(this, "Đã lưu Live Photo vào Bộ sưu tập!", Toast.LENGTH_SHORT).show()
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

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
