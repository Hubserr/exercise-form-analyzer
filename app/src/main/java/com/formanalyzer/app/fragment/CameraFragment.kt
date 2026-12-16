/*
 * Copyright 2023 The TensorFlow Authors. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.formanalyzer.app.fragment

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.Navigation
import com.formanalyzer.app.MainViewModel
import com.formanalyzer.app.estimation.PoseLandmarkerHelper
import com.formanalyzer.app.R
import com.formanalyzer.app.data.AppDatabase
import com.formanalyzer.app.data.TrainingSessionRepository
import com.formanalyzer.app.data.UserSettingsRepository
import com.formanalyzer.app.databinding.FragmentCameraBinding
import com.formanalyzer.app.debug.JitterLogger
import com.formanalyzer.app.squat.BodyPart
import com.formanalyzer.app.squat.ErrorFeedbackTracker
import com.formanalyzer.app.squat.FramingChecker
import com.formanalyzer.app.squat.FramingStatus
import com.formanalyzer.app.squat.PoseLandmarkIndex
import com.formanalyzer.app.squat.PoseLandmarkPoint
import com.formanalyzer.app.squat.SessionRecorder
import com.formanalyzer.app.squat.SquatAnalysisState
import com.formanalyzer.app.squat.SquatAnalyzer
import com.formanalyzer.app.squat.SquatErrorType
import com.formanalyzer.app.squat.SquatPhase
import com.formanalyzer.app.squat.SquatViewMode
import com.formanalyzer.app.estimation.toPoseLandmarkPoint
import com.formanalyzer.app.voice.VoiceFeedbackManager
import com.google.mediapipe.tasks.vision.core.RunningMode
import kotlinx.coroutines.launch
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import androidx.activity.addCallback
import androidx.core.os.bundleOf
import androidx.navigation.fragment.findNavController
import com.formanalyzer.app.squat.RepAnalysis

class CameraFragment : Fragment(), PoseLandmarkerHelper.LandmarkerListener {

    companion object {
        private const val TAG = "Pose Landmarker"
        private const val ENABLE_JITTER_LOG = false
        private const val ENABLE_REP_LOG = false
        private const val REP_LOG_TAG ="RepLog"
        private const val ENABLE_FRAME_LOG = false
        private val FRAME_LOG_LANDMARKS = intArrayOf(11, 12, 23, 24, 25, 26, 27, 28)
    }

    private data class SquatUiState(
        /** Set in which this frame was analyzed*/
        val generation: Int,
        val framing: FramingStatus,
        val analysis: SquatAnalysisState?,
        /** Diagnostics: frame processing times since the previous rep (set only when a rep ends) */
        val procStats: ProcStats? = null
    )

    /** Frame processing time (from frame arrival to MediaPipe result) collected over one rep */
    private data class ProcStats(val frames: Int, val medianMs: Long, val maxMs: Long)

    private var _fragmentCameraBinding: FragmentCameraBinding? = null

    private val fragmentCameraBinding
        get() = _fragmentCameraBinding!!

    private lateinit var poseLandmarkerHelper: PoseLandmarkerHelper
    private val viewModel: MainViewModel by activityViewModels()
    private var preview: Preview? = null
    private var imageAnalyzer: ImageAnalysis? = null
    private var camera: Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraFacing = CameraSelector.LENS_FACING_FRONT
    private val squatAnalyzer = SquatAnalyzer(SquatViewMode.AUTO)
    private val errorFeedbackTracker = ErrorFeedbackTracker()
    private var voiceFeedback: VoiceFeedbackManager? = null
    /** Collects the reps of the current set*/
    private val sessionRecorder = SessionRecorder()

    /** incremented when set is finished, frames analyzedd for an older set are dropped*/
    @Volatile
    private var sessionGeneration = 0


    private var analyzedGeneration = 0

    private val trainingRepository by lazy {
        TrainingSessionRepository(AppDatabase.getInstance(requireContext()))
    }

    private val userSettings by lazy { UserSettingsRepository(requireContext()) }

    private val framingChecker = FramingChecker()
    /** Diagnostics: processing times of frames since the last rep, used only on the analysis thread */
    private val procTimesMs = mutableListOf<Long>()
    private val jitterLogger = if(ENABLE_JITTER_LOG) JitterLogger() else null
    private val frameLogLock = Any()
    private var frameLogWriter: BufferedWriter? = null
    private val frameLogLine = StringBuilder(512)

    /** Blocking ML operations are performed using this executor */
    private lateinit var backgroundExecutor: ExecutorService

    override fun onResume() {
        super.onResume()
        // Make sure that all permissions are still present, since the
        // user could have removed them while the app was in paused state.
        if (!PermissionsFragment.hasPermissions(requireContext())) {
            Navigation.findNavController(
                requireActivity(), R.id.fragment_container
            ).navigate(R.id.action_camera_to_permissions)
        }

        // Start the PoseLandmarkerHelper again when users come back
        // to the foreground.
        backgroundExecutor.execute {
            if(this::poseLandmarkerHelper.isInitialized) {
                if (poseLandmarkerHelper.isClose()) {
                    poseLandmarkerHelper.setupPoseLandmarker()
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if(this::poseLandmarkerHelper.isInitialized) {
            viewModel.setMinPoseDetectionConfidence(poseLandmarkerHelper.minPoseDetectionConfidence)
            viewModel.setMinPoseTrackingConfidence(poseLandmarkerHelper.minPoseTrackingConfidence)
            viewModel.setMinPosePresenceConfidence(poseLandmarkerHelper.minPosePresenceConfidence)
            viewModel.setDelegate(poseLandmarkerHelper.currentDelegate)

            // Close the PoseLandmarkerHelper and release resources
            backgroundExecutor.execute { poseLandmarkerHelper.clearPoseLandmarker() }
        }
    }

    override fun onDestroyView() {
        closeFrameLog()
        _fragmentCameraBinding = null
        voiceFeedback?.shutdown()
        voiceFeedback=null
        super.onDestroyView()

        // Shut down our background executor
        backgroundExecutor.shutdown()
        backgroundExecutor.awaitTermination(
            Long.MAX_VALUE, TimeUnit.NANOSECONDS
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _fragmentCameraBinding =
            FragmentCameraBinding.inflate(inflater, container, false)

        return fragmentCameraBinding.root
    }

    @SuppressLint("MissingPermission")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        voiceFeedback = VoiceFeedbackManager(requireContext())

        voiceFeedback?.enabled = userSettings.voiceFeedbackEnabled

        sessionRecorder.finish(System.currentTimeMillis())
        startNewSet()

        fragmentCameraBinding.finishSetButton.setOnClickListener { finishSet() }

        // Leaving the camera in the middle of a set asks whether to save it.
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner) {
            if (sessionRecorder.repCount > 0) {
                confirmLeavingSet()
            } else {
                findNavController().popBackStack()
            }
        }


        // Initialize our background executor
        backgroundExecutor = Executors.newSingleThreadExecutor()

        // Wait for the views to be properly laid out
        fragmentCameraBinding.viewFinder.post {
            // Set up the camera and its use cases
            setUpCamera()
        }

        // Create the PoseLandmarkerHelper that will handle the inference
        backgroundExecutor.execute {
            poseLandmarkerHelper = PoseLandmarkerHelper(
                context = requireContext(),
                runningMode = RunningMode.LIVE_STREAM,
                minPoseDetectionConfidence = viewModel.currentMinPoseDetectionConfidence,
                minPoseTrackingConfidence = viewModel.currentMinPoseTrackingConfidence,
                minPosePresenceConfidence = viewModel.currentMinPosePresenceConfidence,
                currentDelegate = viewModel.currentDelegate,
                poseLandmarkerHelperListener = this
            )
        }

        // Attach listeners to UI control widgets
        initBottomSheetControls()
    }
    private fun confirmLeavingSet() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.leave_set_title)
            .setMessage(getString(R.string.leave_set_message, sessionRecorder.repCount))
            .setPositiveButton(R.string.leave_set_save) { _, _ -> finishSet() }
            .setNegativeButton(R.string.leave_set_discard) { _, _ -> findNavController().popBackStack() }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    private fun initBottomSheetControls() {
        // init bottom sheet settings

        fragmentCameraBinding.bottomSheetLayout.detectionThresholdValue.text =
            String.format(
                Locale.US, "%.2f", viewModel.currentMinPoseDetectionConfidence
            )
        fragmentCameraBinding.bottomSheetLayout.trackingThresholdValue.text =
            String.format(
                Locale.US, "%.2f", viewModel.currentMinPoseTrackingConfidence
            )
        fragmentCameraBinding.bottomSheetLayout.presenceThresholdValue.text =
            String.format(
                Locale.US, "%.2f", viewModel.currentMinPosePresenceConfidence
            )

        // When clicked, lower pose detection score threshold floor
        fragmentCameraBinding.bottomSheetLayout.detectionThresholdMinus.setOnClickListener {
            if (poseLandmarkerHelper.minPoseDetectionConfidence >= 0.2) {
                poseLandmarkerHelper.minPoseDetectionConfidence -= 0.1f
                updateControlsUi()
            }
        }

        // When clicked, raise pose detection score threshold floor
        fragmentCameraBinding.bottomSheetLayout.detectionThresholdPlus.setOnClickListener {
            if (poseLandmarkerHelper.minPoseDetectionConfidence <= 0.8) {
                poseLandmarkerHelper.minPoseDetectionConfidence += 0.1f
                updateControlsUi()
            }
        }

        // When clicked, lower pose tracking score threshold floor
        fragmentCameraBinding.bottomSheetLayout.trackingThresholdMinus.setOnClickListener {
            if (poseLandmarkerHelper.minPoseTrackingConfidence >= 0.2) {
                poseLandmarkerHelper.minPoseTrackingConfidence -= 0.1f
                updateControlsUi()
            }
        }

        // When clicked, raise pose tracking score threshold floor
        fragmentCameraBinding.bottomSheetLayout.trackingThresholdPlus.setOnClickListener {
            if (poseLandmarkerHelper.minPoseTrackingConfidence <= 0.8) {
                poseLandmarkerHelper.minPoseTrackingConfidence += 0.1f
                updateControlsUi()
            }
        }

        // When clicked, lower pose presence score threshold floor
        fragmentCameraBinding.bottomSheetLayout.presenceThresholdMinus.setOnClickListener {
            if (poseLandmarkerHelper.minPosePresenceConfidence >= 0.2) {
                poseLandmarkerHelper.minPosePresenceConfidence -= 0.1f
                updateControlsUi()
            }
        }

        // When clicked, raise pose presence score threshold floor
        fragmentCameraBinding.bottomSheetLayout.presenceThresholdPlus.setOnClickListener {
            if (poseLandmarkerHelper.minPosePresenceConfidence <= 0.8) {
                poseLandmarkerHelper.minPosePresenceConfidence += 0.1f
                updateControlsUi()
            }
        }

        // When clicked, change the underlying hardware used for inference.
        // Current options are CPU and GPU
        fragmentCameraBinding.bottomSheetLayout.spinnerDelegate.setSelection(
            viewModel.currentDelegate, false
        )
        fragmentCameraBinding.bottomSheetLayout.spinnerDelegate.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    p0: AdapterView<*>?, p1: View?, p2: Int, p3: Long
                ) {
                    try {
                        poseLandmarkerHelper.currentDelegate = p2
                        updateControlsUi()
                    } catch(e: UninitializedPropertyAccessException) {
                        Log.e(TAG, "PoseLandmarkerHelper has not been initialized yet.")
                    }
                }

                override fun onNothingSelected(p0: AdapterView<*>?) {
                    /* no op */
                }
            }

        // When clicked, change the underlying model used for object detection
        fragmentCameraBinding.bottomSheetLayout.spinnerModel.setSelection(
            viewModel.currentModel,
            false
        )
        fragmentCameraBinding.bottomSheetLayout.spinnerModel.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    p0: AdapterView<*>?,
                    p1: View?,
                    p2: Int,
                    p3: Long
                ) {
                    poseLandmarkerHelper.currentModel = p2
                    updateControlsUi()
                }

                override fun onNothingSelected(p0: AdapterView<*>?) {
                    /* no op */
                }
            }
    }

    // Update the values displayed in the bottom sheet. Reset Poselandmarker
    // helper.
    private fun updateControlsUi() {
        if(this::poseLandmarkerHelper.isInitialized) {
            fragmentCameraBinding.bottomSheetLayout.detectionThresholdValue.text =
                String.format(
                    Locale.US,
                    "%.2f",
                    poseLandmarkerHelper.minPoseDetectionConfidence
                )
            fragmentCameraBinding.bottomSheetLayout.trackingThresholdValue.text =
                String.format(
                    Locale.US,
                    "%.2f",
                    poseLandmarkerHelper.minPoseTrackingConfidence
                )
            fragmentCameraBinding.bottomSheetLayout.presenceThresholdValue.text =
                String.format(
                    Locale.US,
                    "%.2f",
                    poseLandmarkerHelper.minPosePresenceConfidence
                )

            // Needs to be cleared instead of reinitialized because the GPU
            // delegate needs to be initialized on the thread using it when applicable
            backgroundExecutor.execute {
                poseLandmarkerHelper.clearPoseLandmarker()
                poseLandmarkerHelper.setupPoseLandmarker()
            }
            fragmentCameraBinding.overlay.clear()
        }
    }

    // Initialize CameraX, and prepare to bind the camera use cases
    private fun setUpCamera() {
        val cameraProviderFuture =
            ProcessCameraProvider.getInstance(requireContext())
        cameraProviderFuture.addListener(
            {
                // CameraProvider
                cameraProvider = cameraProviderFuture.get()

                // Build and bind the camera use cases
                bindCameraUseCases()
            }, ContextCompat.getMainExecutor(requireContext())
        )
    }

    // Declare and bind preview, capture and analysis use cases
    @SuppressLint("UnsafeOptInUsageError")
    private fun bindCameraUseCases() {

        // CameraProvider
        val cameraProvider = cameraProvider
            ?: throw IllegalStateException("Camera initialization failed.")

        val cameraSelector =
            CameraSelector.Builder().requireLensFacing(cameraFacing).build()

        // Preview. Only using the 4:3 ratio because this is the closest to our models
        preview = Preview.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3)
            .setTargetRotation(fragmentCameraBinding.viewFinder.display.rotation)
            .build()

        // ImageAnalysis. Using RGBA 8888 to match how our models work
        imageAnalyzer =
            ImageAnalysis.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3)
                .setTargetRotation(fragmentCameraBinding.viewFinder.display.rotation)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                // The analyzer can then be assigned to the instance
                .also {
                    it.setAnalyzer(backgroundExecutor) { image ->
                        detectPose(image)
                    }
                }

        // Must unbind the use-cases before rebinding them
        cameraProvider.unbindAll()

        try {
            // A variable number of use-cases can be passed here -
            // camera provides access to CameraControl & CameraInfo
            camera = cameraProvider.bindToLifecycle(
                this, cameraSelector, preview, imageAnalyzer
            )

            // Attach the viewfinder's surface provider to preview use case
            preview?.setSurfaceProvider(fragmentCameraBinding.viewFinder.surfaceProvider)
        } catch (exc: Exception) {
            Log.e(TAG, "Use case binding failed", exc)
        }
    }

    private fun detectPose(imageProxy: ImageProxy) {
        if(this::poseLandmarkerHelper.isInitialized) {
            poseLandmarkerHelper.detectLiveStream(
                imageProxy = imageProxy,
                isFrontCamera = cameraFacing == CameraSelector.LENS_FACING_FRONT
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        imageAnalyzer?.targetRotation =
            fragmentCameraBinding.viewFinder.display.rotation
    }

    // Runs the squat analysis on  the  MediaPipe result thread
    override fun onResults(
        resultBundle: PoseLandmarkerHelper.ResultBundle
    ) {

        val uiState = analyzeFrame(resultBundle)

        activity?.runOnUiThread {
            if (_fragmentCameraBinding != null) {
                fragmentCameraBinding.bottomSheetLayout.inferenceTimeVal.text =
                    String.format("%d ms", resultBundle.inferenceTime)

                // Pass necessary information to OverlayView for drawing on the canvas
                fragmentCameraBinding.overlay.setResults(
                    resultBundle.results.first(),
                    resultBundle.inputImageHeight,
                    resultBundle.inputImageWidth,
                    RunningMode.LIVE_STREAM
                )

                // Force a redraw
                fragmentCameraBinding.overlay.invalidate()

                updateSquatUi(uiState)
            }
        }
    }

    private fun analyzeFrame(resultBundle: PoseLandmarkerHelper.ResultBundle): SquatUiState{

        val timestampMs = resultBundle.results.firstOrNull()?.timestampMs() ?: 0L
        val generation = sessionGeneration
        if(generation != analyzedGeneration){
            // New set was started from UI thread. Reset here, on the analyis thread so the analyzer
            // and the framing check are never used from two threads at once
            squatAnalyzer.reset()
            framingChecker.reset()
            procTimesMs.clear()
            analyzedGeneration = generation
            if (ENABLE_FRAME_LOG) openFrameLog()
        }
        val landmarks = resultBundle.results.firstOrNull()
            ?.landmarks()
            ?.firstOrNull()
            ?.map { it.toPoseLandmarkPoint() }
            ?:emptyList()

        val aspectRatio = resultBundle.inputImageWidth.toDouble() / resultBundle.inputImageHeight
        jitterLogger?.log(landmarks, aspectRatio, timestampMs)

        val framing = framingChecker.update(landmarks)
        val analysis = if (framing.isReady) {
            if (ENABLE_FRAME_LOG) logFrame(landmarks, timestampMs, aspectRatio)
            squatAnalyzer.processFrame(
                rawLandmarks = landmarks,
                timestampMs = timestampMs,
                aspectRatio = aspectRatio
            )
        } else {
            null
        }

        var procStats: ProcStats? = null
        if (ENABLE_REP_LOG) {
            procTimesMs += resultBundle.inferenceTime
            if (analysis?.lastCompletedRep != null || analysis?.suppressedRep != null) {
                val sorted = procTimesMs.sorted()
                procStats = ProcStats(sorted.size, sorted[sorted.size / 2], sorted.last())
                procTimesMs.clear()
            }
        }

        return SquatUiState(generation,framing, analysis, procStats)

    }

    private fun openFrameLog() {
        synchronized(frameLogLock) {
            closeFrameLogLocked()
            val dir = context?.getExternalFilesDir("frames") ?: return
            val name = "frames_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".csv"
            try {
                val writer = BufferedWriter(FileWriter(File(dir, name)))
                val header = StringBuilder("timestampMs,aspectRatio")
                for (index in FRAME_LOG_LANDMARKS) {
                    header.append(",x").append(index).append(",y").append(index).append(",v").append(index)
                }
                writer.write(header.toString())
                writer.newLine()
                frameLogWriter = writer
            } catch (e: IOException) {
                Log.e(TAG, "Failed to open the frame log", e)
            }
        }
    }

    private fun logFrame(landmarks: List<PoseLandmarkPoint>, timestampMs: Long, aspectRatio: Double) {
        synchronized(frameLogLock) {
            val writer = frameLogWriter ?: return
            val line = frameLogLine
            line.setLength(0)
            line.append(timestampMs).append(',').append(aspectRatio)
            val detected = landmarks.size > PoseLandmarkIndex.RIGHT_ANKLE
            for (index in FRAME_LOG_LANDMARKS) {
                if (detected) {
                    val point = landmarks[index]
                    line.append(',').append(point.x).append(',').append(point.y).append(',').append(point.visibility)
                } else {
                    line.append(",,,")
                }
            }
            try {
                writer.append(line)
                writer.newLine()
            } catch (e: IOException) {
                Log.e(TAG, "Failed to write the frame log", e)
                closeFrameLogLocked()
            }
        }
    }

    private fun closeFrameLog() {
        synchronized(frameLogLock) { closeFrameLogLocked() }
    }

    private fun closeFrameLogLocked() {
        val writer = frameLogWriter ?: return
        frameLogWriter = null
        try {
            writer.flush()
            writer.close()
        } catch (e: IOException) {
            Log.e(TAG, "Failed to close the frame log", e)
        }
    }

    /** REP = counted rep, SKIP = rep ignored by the minimum interval between reps.
     * Fields after the error list: max trunk velocity over the whole rep (without the knee angle
     * limit), number of frames, median and max frame processing time [ms], rep duration [ms]. */
    private fun logRep(prefix: String, rep: RepAnalysis, viewMode: SquatViewMode, proc: ProcStats?) {
        Log.d(
            REP_LOG_TAG,
            String.format(
                Locale.US, "%s,%d,%d,%s,%.2f,%.2f,%.2f,%s,%.2f,%d,%d,%d,%d,%.2f,%.2f,%.2f,%.4f,%.4f",
                prefix, System.currentTimeMillis(), rep.repNumber, viewMode.name,
                rep.minKneeAngleDeg, rep.maxTrunkLeanVelocityDegPerSec,
                rep.maxKneeValgusDeviationDeg,
                rep.errors.joinToString("|") { it.name },
                rep.maxTrunkLeanVelocityFullRepDegPerSec,
                proc?.frames ?: 0, proc?.medianMs ?: 0L, proc?.maxMs ?: 0L,
                rep.durationMs,
                rep.valgusDevLeftDeg, rep.valgusDevRightDeg, rep.valgusDevChosenDeg,
                rep.medialShiftLeft, rep.medialShiftRight
            )
        )
    }
    private fun updateSquatUi(uiState: SquatUiState) {
        val binding = _fragmentCameraBinding ?: return

        if(uiState.generation!= sessionGeneration) return

        updateFramingChecklist(uiState.framing)

        val state = uiState.analysis
        if (state == null) {
            binding.repCountText.text = getString(R.string.squat_reps, 0)
            binding.squatStatusText.text = getString(R.string.squat_get_into_position)
            return
        }
        sessionRecorder.start(System.currentTimeMillis())
        sessionRecorder.record(state)

        errorFeedbackTracker.newErrors(state).forEach { error -> voiceFeedback?.speak(voiceCue(error)) }

        binding.repCountText.text = getString(R.string.squat_reps, state.repCount)

        val kneeAngle = state.currentKneeAngleDeg
        binding.squatStatusText.text = if (state.personDetected && kneeAngle != null) {
            getString(R.string.squat_status, kneeAngle, phaseLabel(state.phase),viewLabel(state.viewMode))
        } else {
            getString(R.string.squat_no_person)
        }

        if (ENABLE_REP_LOG) {
            state.suppressedRep?.let { logRep("SKIP", it, state.viewMode, uiState.procStats) }
        }

        state.lastCompletedRep?.let { rep ->
            if (ENABLE_REP_LOG) logRep("REP", rep, state.viewMode, uiState.procStats)
            binding.lastRepText.text = if (rep.isCorrect) {
                getString(
                    R.string.squat_last_rep_ok,
                    rep.repNumber,
                    rep.minKneeAngleDeg,
                    rep.maxTrunkLeanVelocityDegPerSec
                )
            } else {
                getString(
                    R.string.squat_last_rep_errors,
                    rep.repNumber,
                    rep.minKneeAngleDeg,
                    rep.maxTrunkLeanVelocityDegPerSec,
                    rep.errors.joinToString(", ") { errorLabel(it) }
                )
            }
        }


    }

    private fun updateFramingChecklist(framing: FramingStatus) {
        val binding = _fragmentCameraBinding ?: return

        binding.finishSetButton.isVisible = framing.isReady

        if (framing.isReady) {
            binding.framingChecklist.visibility = View.GONE
            return
        }
        binding.framingChecklist.visibility = View.VISIBLE
        setFramingItem(binding.framingHeadText, BodyPart.HEAD, R.string.framing_head, framing)
        setFramingItem(binding.framingTorsoText, BodyPart.TORSO, R.string.framing_torso, framing)
        setFramingItem(binding.framingLegsText, BodyPart.LEGS, R.string.framing_legs, framing)
        setFramingItem(binding.framingFeetText, BodyPart.FEET, R.string.framing_feet, framing)
    }

    private fun setFramingItem(
        view: TextView,
        part: BodyPart,
        labelRes: Int,
        framing: FramingStatus
    ) {
        val visible = part in framing.visibleParts
        val format = if (visible) R.string.framing_item_ok else R.string.framing_item_missing
        view.text = getString(format, getString(labelRes))
        view.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (visible) R.color.framing_ok else R.color.framing_missing
            )
        )
    }
    private fun phaseLabel(phase: SquatPhase): String =getString(
        when(phase){
            SquatPhase.STANDING->R.string.squat_phase_standing
            SquatPhase.DESCENDING->R.string.squat_phase_descending
            SquatPhase.ASCENDING->R.string.squat_phase_ascending
        }
    )

    private fun viewLabel(view: SquatViewMode): String = getString(
        when (view) {
            SquatViewMode.SIDE -> R.string.squat_view_side
            SquatViewMode.FRONT -> R.string.squat_view_front
            SquatViewMode.AUTO -> R.string.squat_view_auto
        }
    )
    private fun errorLabel(error: SquatErrorType): String = getString(
        when (error) {
            SquatErrorType.INSUFFICIENT_DEPTH -> R.string.squat_error_insufficient_depth
            SquatErrorType.KNEE_VALGUS -> R.string.squat_error_knee_valgus
            SquatErrorType.EXCESSIVE_BACK_ROUNDING -> R.string.squat_error_back_rounding
        }

    )
    private fun voiceCue(error: SquatErrorType): String=getString(
        when(error){
            SquatErrorType.INSUFFICIENT_DEPTH -> R.string.voice_insufficient_depth
            SquatErrorType.EXCESSIVE_BACK_ROUNDING -> R.string.voice_back_rounding
            SquatErrorType.KNEE_VALGUS -> R.string.voice_knee_valgus
        }

    )


    override fun onError(error: String, errorCode: Int) {
        activity?.runOnUiThread {
            Toast.makeText(requireContext(), error, Toast.LENGTH_SHORT).show()
            if (errorCode == PoseLandmarkerHelper.GPU_ERROR) {
                fragmentCameraBinding.bottomSheetLayout.spinnerDelegate.setSelection(
                    PoseLandmarkerHelper.DELEGATE_CPU, false
                )
            }
        }
    }

    /** Ends the current set, saves it, shows its summary and starts a new one. */
    /** Ends the current set; if it has repetitions, saves it and opens its summary. */
    private fun finishSet() {
        val summary = sessionRecorder.finish(System.currentTimeMillis())
        startNewSet()

        if (summary == null || summary.totalReps == 0) {
            Toast.makeText(requireContext(), R.string.set_no_reps, Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch {
            try {
                val sessionId = trainingRepository.saveSession(summary)
                val navController = findNavController()
                // The user may have left the camera screen while the set was being saved.
                if (navController.currentDestination?.id == R.id.camera_fragment) {
                    navController.navigate(
                        R.id.action_camera_to_summary,
                        bundleOf(SessionSummaryFragment.ARG_SESSION_ID to sessionId)
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save the set", e)
                Toast.makeText(requireContext(), R.string.set_save_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Makes the analysis start a new set (from the next analyzed frame). */
    private fun startNewSet() {
        if (ENABLE_FRAME_LOG) closeFrameLog()
        sessionGeneration++
        errorFeedbackTracker.reset()
        _fragmentCameraBinding?.lastRepText?.text = ""
    }

}
