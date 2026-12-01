package com.fishlegal.app.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.location.Location
import android.os.Bundle
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.fishlegal.app.R
import com.fishlegal.app.data.AppDatabase
import com.fishlegal.app.data.CatchLog
import com.fishlegal.app.ml.FishClassifier
import com.fishlegal.app.ml.LabelMap
import com.fishlegal.app.location.ZoneLookup
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class CameraActivity : AppCompatActivity() {

    private lateinit var classifier: FishClassifier
    private var modelReady = false
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var torchOn = false

    companion object {
        private const val MIN_CONFIDENCE = 0.4f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera)

        classifier = FishClassifier(this)
        try {
            LabelMap.load(this)
            classifier.loadModel()
            modelReady = true
        } catch (e: Exception) {
            // Placeholder/missing model (e.g. not yet trained or synced). Continue
            // without crashing — capture still records the photo, location and
            // zone; the result screen will say the species couldn't be identified.
            e.printStackTrace()
            modelReady = false
        }

        startCamera()

        findViewById<android.widget.Button>(R.id.btnCapture).setOnClickListener {
            capturePhoto()
        }

        findViewById<android.widget.ImageButton>(R.id.btnFlashlight).setOnClickListener {
            toggleFlashlight()
        }
    }

    private fun toggleFlashlight() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) return
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(findViewById<androidx.camera.view.PreviewView>(R.id.previewView).surfaceProvider)
            }
            imageCapture = ImageCapture.Builder().build()
            val selector = CameraSelector.DEFAULT_BACK_CAMERA
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, selector, preview, imageCapture)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("MissingPermission")
    private fun capturePhoto() {
        val capture = imageCapture ?: return
        val photoFile = File(filesDir, "catch_${System.currentTimeMillis()}.jpg")
        val outputOptions = ImageCapture.OutputFileOptions.Builder(photoFile).build()

        capture.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    fetchLocation { location -> processCapture(photoFile, location) }
                }

                override fun onError(exception: ImageCaptureException) {
                    exception.printStackTrace()
                }
            }
        )
    }

    /**
     * lastLocation is frequently null right after install/permission grant since
     * nothing has requested a fix yet. Fall back to an active one-shot request so
     * the regulation lookup for the zone the user is actually in doesn't silently
     * fail. Still works fully offline once GPS has a fix (no network needed).
     */
    @SuppressLint("MissingPermission")
    private fun fetchLocation(onResult: (Location?) -> Unit) {
        val client = LocationServices.getFusedLocationProviderClient(this)
        client.lastLocation.addOnSuccessListener { cached ->
            if (cached != null) {
                onResult(cached)
            } else {
                val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 0)
                    .setMaxUpdates(1)
                    .build()
                val callback = object : LocationCallback() {
                    override fun onLocationResult(result: LocationResult) {
                        client.removeLocationUpdates(this)
                        onResult(result.lastLocation)
                    }
                }
                client.requestLocationUpdates(request, callback, Looper.getMainLooper())
            }
        }.addOnFailureListener {
            onResult(null)
        }
    }

    private fun processCapture(photoFile: File, location: Location?) {
        CoroutineScope(Dispatchers.Main).launch {
            val bitmap = withContext(Dispatchers.IO) {
                android.graphics.BitmapFactory.decodeFile(photoFile.absolutePath)
            }
            val prediction = if (modelReady) {
                try {
                    withContext(Dispatchers.Default) { classifier.classify(bitmap) }
                } catch (e: Exception) {
                    e.printStackTrace()
                    FishClassifier.Prediction(-1, 0f)
                }
            } else {
                FishClassifier.Prediction(-1, 0f)
            }
            // Below this confidence, treat it as "not confidently identified" rather
            // than asserting a species — a wrong guess here is worse than no guess
            // when someone's deciding whether a catch is legal to keep.
            val speciesId = if (prediction.labelIndex >= 0 && prediction.confidence >= MIN_CONFIDENCE) {
                LabelMap.speciesIdForIndex(prediction.labelIndex)
            } else {
                null
            }

            val db = AppDatabase.get(applicationContext)
            val lat = location?.latitude ?: 0.0
            val lon = location?.longitude ?: 0.0

            val zones = withContext(Dispatchers.IO) { db.regulationDao().getAllZones() }
            val zone = ZoneLookup.findZone(lat, lon, zones)

            withContext(Dispatchers.IO) {
                db.catchLogDao().insert(
                    CatchLog(
                        photoPath = photoFile.absolutePath,
                        speciesId = speciesId,
                        confidence = prediction.confidence,
                        latitude = lat,
                        longitude = lon,
                        zoneId = zone?.zoneId,
                        timestamp = System.currentTimeMillis()
                    )
                )
            }

            val intent = Intent(this@CameraActivity, ResultActivity::class.java).apply {
                putExtra(ResultActivity.EXTRA_SPECIES_ID, speciesId)
                putExtra(ResultActivity.EXTRA_CONFIDENCE, prediction.confidence)
                putExtra(ResultActivity.EXTRA_ZONE_ID, zone?.zoneId)
            }
            startActivity(intent)
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        camera?.cameraControl?.enableTorch(false)
        if (modelReady) classifier.close()
    }
}
