package com.sd.lib.compose.facepreview

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import com.google.common.truth.Truth.assertThat
import com.sd.lib.compose.camera.CameraFocusState
import com.sd.lib.compose.camera.CameraFrameTransformToken
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(JUnit4::class)
class FacePreviewStateTest {
  @Test
  fun analyzeFrame_passesFrameDataToCustomStability() {
    var receivedFrame: FacePreviewAnalysisFrame? = null
    val state = FacePreviewState(
      stability = statelessStability { frame ->
        receivedFrame = frame
        false
      },
    )
    state.updatePreviewSize(IntSize(100, 200))
    val imageFaceRect = Rect(1f, 2f, 21f, 42f)
    val faceRect = Rect(10f, 20f, 30f, 60f)

    state.processFrame(
      faceRect = faceRect,
      imageFaceRect = imageFaceRect,
      focusState = CameraFocusState.Focused,
    )

    val frame = checkNotNull(receivedFrame)
    assertThat(frame.imageFaceRect).isEqualTo(imageFaceRect)
    assertThat(frame.faceRect).isEqualTo(faceRect)
    assertThat(frame.previewSize).isEqualTo(Size(100f, 200f))
    assertThat(frame.cameraFrame.focusState).isEqualTo(CameraFocusState.Focused)
  }

  @Test
  fun analyzeFrame_newStateResetsReusedStabilityBeforeFirstFrame() {
    var currentTimeMillis = 0L
    val stability = DefaultFacePreviewStability(
      timeSourceMillis = { currentTimeMillis },
      sizeRatio = 0f,
      requiredStableDurationMillis = 500L,
    )
    val firstState = FacePreviewState(stability)
    val faceRect = Rect(25f, 25f, 75f, 75f)
    firstState.updatePreviewSize(IntSize(100, 100))
    assertThat(firstState.processFrame(faceRect)?.isStable).isFalse()

    val secondState = FacePreviewState(stability)
    currentTimeMillis = 500L
    secondState.updatePreviewSize(IntSize(100, 100))
    assertThat(secondState.processFrame(faceRect)?.isStable).isFalse()
    currentTimeMillis = 1_000L
    assertThat(secondState.processFrame(faceRect)?.isStable).isTrue()
  }

  @Test
  fun analyzeFrame_missingFace_ignoresStableResult() {
    val state = stateWithResult(true)
    state.updatePreviewSize(IntSize(100, 100))

    val result = state.processFrame(Rect.Zero)

    assertThat(result?.isStable).isFalse()
    assertThat(state.faceRect.value).isEqualTo(Rect.Zero)
    assertThat(state.isStable.value).isFalse()
    assertThat(state.shouldDetectFace).isTrue()
  }

  @Test
  fun analyzeFrame_stableResultStopsDetectionUntilReset() {
    var stable = false
    var onFrameCount = 0
    var resetCount = 0
    val state = FacePreviewState(
      stability = object : FacePreviewStability {
        override fun onFrame(frame: FacePreviewAnalysisFrame): Boolean {
          onFrameCount++
          return stable
        }

        override fun reset() {
          resetCount++
        }
      },
    )
    state.updatePreviewSize(IntSize(100, 100))
    val faceRect = Rect(10f, 20f, 30f, 40f)

    assertThat(state.processFrame(faceRect)?.isStable).isFalse()
    stable = true
    assertThat(state.processFrame(faceRect)?.isStable).isTrue()
    assertThat(onFrameCount).isEqualTo(2)
    assertThat(state.shouldDetectFace).isFalse()
    assertThat(state.processFrame(faceRect)).isNull()

    stable = false
    state.resetStability()

    assertThat(resetCount).isEqualTo(1)
    assertThat(state.isStable.value).isFalse()
    assertThat(state.shouldDetectFace).isTrue()
    assertThat(state.processFrame(faceRect)?.isStable).isFalse()
    assertThat(resetCount).isEqualTo(2)
    assertThat(onFrameCount).isEqualTo(3)
  }

  @Test
  fun withAnalysisSession_withoutPreviewSizeOrWhileLocked_returnsNull() {
    val state = stateWithResult(false)
    assertThat(state.withAnalysisSession { _, _ -> "ran" }).isNull()

    state.updatePreviewSize(IntSize(100, 100))
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val executor = Executors.newSingleThreadExecutor()
    try {
      val firstCall = executor.submit<String?> {
        state.withAnalysisSession { _, _ ->
          entered.countDown()
          check(release.await(5, TimeUnit.SECONDS))
          "first"
        }
      }
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()

      assertThat(state.withAnalysisSession { _, _ -> "second" }).isNull()

      release.countDown()
      assertThat(firstCall.get(5, TimeUnit.SECONDS)).isEqualTo("first")
      assertThat(state.withAnalysisSession { _, _ -> "third" }).isEqualTo("third")
    } finally {
      release.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun resetTracking_clearsUiImmediatelyAndResetsAlgorithmOnNextFrame() {
    var resetCount = 0
    val state = FacePreviewState(
      stability = object : FacePreviewStability {
        override fun onFrame(frame: FacePreviewAnalysisFrame): Boolean {
          return false
        }

        override fun reset() {
          resetCount++
        }
      },
    )
    state.updatePreviewSize(IntSize(100, 100))
    val faceRect = Rect(10f, 20f, 30f, 40f)
    state.processFrame(faceRect)

    state.resetTracking()

    assertThat(resetCount).isEqualTo(1)
    assertThat(state.faceRect.value).isEqualTo(Rect.Zero)
    assertThat(state.shouldDetectFace).isTrue()
    state.processFrame(faceRect)
    assertThat(resetCount).isEqualTo(2)
  }

  @Test
  fun resetTracking_keepsDeliveredStableState() {
    var resetCount = 0
    val state = FacePreviewState(
      stability = object : FacePreviewStability {
        override fun onFrame(frame: FacePreviewAnalysisFrame): Boolean {
          return true
        }

        override fun reset() {
          resetCount++
        }
      },
    )
    state.updatePreviewSize(IntSize(100, 100))
    state.processFrame(Rect(10f, 20f, 30f, 40f))

    state.resetTracking()

    assertThat(resetCount).isEqualTo(1)
    assertThat(state.isStable.value).isTrue()
    assertThat(state.shouldDetectFace).isFalse()
  }

  @Test
  fun resetTracking_discardsStableResultThatWasNotPublished() {
    val state = stateWithResult(true)
    state.updatePreviewSize(IntSize(100, 100))
    val result = checkNotNull(
      state.processFrame(
        faceRect = Rect(10f, 20f, 30f, 40f),
        publish = false,
      ),
    )
    assertThat(state.shouldDetectFace).isFalse()
    assertThat(state.isStable.value).isFalse()

    state.resetTracking()

    assertThat(state.shouldDetectFace).isTrue()
    assertThat(state.publishAnalysisResult(result)).isFalse()
    assertThat(state.isStable.value).isFalse()
  }

  @Test
  fun resetTracking_preservesDetectorPause() {
    val state = stateWithResult(false)
    val expected = IllegalStateException("expected")
    state.updatePreviewSize(IntSize(100, 100))
    state.stopDetectionAfterError(expected)

    state.resetTracking()

    assertThat(state.faceRect.value).isEqualTo(Rect.Zero)
    assertThat(state.failure.value).isSameInstanceAs(expected)
    assertThat(state.shouldDetectFace).isFalse()
  }

  @Test
  fun stopDetectionAfterError_discardsQueuedResultAndPauses() {
    var onFrameCount = 0
    val expected = IllegalStateException("expected")
    val state = FacePreviewState(
      stability = statelessStability {
        onFrameCount++
        false
      },
    )
    state.updatePreviewSize(IntSize(100, 100))
    val queuedResult = checkNotNull(
      state.processFrame(
        faceRect = Rect(10f, 20f, 30f, 40f),
        publish = false,
      ),
    )

    state.stopDetectionAfterError(expected)

    assertThat(state.publishAnalysisResult(queuedResult)).isFalse()
    assertThat(state.faceRect.value).isEqualTo(Rect.Zero)
    assertThat(state.isStable.value).isFalse()
    assertThat(state.failure.value).isSameInstanceAs(expected)
    assertThat(state.shouldDetectFace).isFalse()
    assertThat(state.processFrame(Rect(10f, 20f, 30f, 40f))).isNull()
    assertThat(onFrameCount).isEqualTo(1)
  }

  @Test
  fun pauseForAnalysisError_blocksSubsequentFramesUntilHandledOrGenerationChanges() {
    val state = stateWithResult(false)
    state.updatePreviewSize(IntSize(100, 100))
    val generation = state.currentAnalysisGeneration

    assertThat(state.pauseForAnalysisError(generation)).isTrue()
    assertThat(state.pauseForAnalysisError(generation)).isFalse()
    assertThat(state.shouldDetectFace).isFalse()
    assertThat(state.withAnalysisSession { _, _ -> "blocked" }).isNull()

    state.resetTracking()
    assertThat(state.shouldDetectFace).isTrue()
    assertThat(state.withAnalysisSession { _, _ -> "resumed" }).isEqualTo("resumed")
  }

  @Test
  fun evaluateStability_beforeCompleteFrameAnalysis_keepsShouldDetectTrueOnFailure() {
    val state = stateWithResult(true)
    state.updatePreviewSize(IntSize(100, 100))

    val evaluation = state.withAnalysisSession { generation, previewSize ->
      state.evaluateStability(
        generation = generation,
        transformToken = null,
        frame = syntheticFrame(Rect(10f, 20f, 30f, 40f), previewSize),
      )
    }

    assertThat(evaluation?.isStable).isTrue()
    assertThat(state.shouldDetectFace).isTrue()
  }

  @Test
  fun defaultStability_attachedToState_defersUiUpdateUntilPublishAndClearsImmediatelyOnMainThread() {
    val stability = DefaultFacePreviewStability(
      sizeRatio = 0.5f,
      requiredStableDurationMillis = 0L,
    )
    val state = FacePreviewState(stability)
    state.updatePreviewSize(IntSize(100, 100))

    val unpublishedResult = checkNotNull(
      state.processFrame(
        faceRect = Rect(35f, 35f, 65f, 65f),
        publish = false,
      ),
    )
    assertThat(stability.isStill.value).isFalse()
    assertThat(stability.currentFramingStatus.value).isNull()

    check(state.publishAnalysisResult(unpublishedResult))
    assertThat(stability.isStill.value).isTrue()
    assertThat(stability.currentFramingStatus.value).isEqualTo(FacePreviewFramingStatus.FaceTooSmall)

    state.resetTracking()
    assertThat(stability.isStill.value).isFalse()
    assertThat(stability.currentFramingStatus.value).isNull()

    state.processFrame(faceRect = Rect(35f, 35f, 65f, 65f))
    assertThat(stability.currentFramingStatus.value).isEqualTo(FacePreviewFramingStatus.FaceTooSmall)

    state.stopDetectionAfterError(IllegalStateException("failed"))
    assertThat(stability.isStill.value).isFalse()
    assertThat(stability.currentFramingStatus.value).isNull()

    state.resetStability()
    state.processFrame(faceRect = Rect(20f, 20f, 80f, 80f))
    assertThat(state.isStable.value).isTrue()
    assertThat(stability.isStill.value).isTrue()
    assertThat(stability.currentFramingStatus.value).isEqualTo(FacePreviewFramingStatus.FaceSuitable)

    state.resetStability()
    assertThat(stability.isStill.value).isFalse()
    assertThat(stability.currentFramingStatus.value).isNull()
  }

  @Test
  fun onPreviewDisposed_resetsPreviewSizeToZeroAndClearsUnfinishedTracking() {
    val stability = DefaultFacePreviewStability(
      sizeRatio = 0.5f,
      requiredStableDurationMillis = 0L,
    )
    val state = FacePreviewState(stability)
    state.updatePreviewSize(IntSize(100, 100))
    state.processFrame(Rect(35f, 35f, 65f, 65f))
    assertThat(state.previewSize.value).isEqualTo(Size(100f, 100f))
    assertThat(state.faceRect.value).isNotEqualTo(Rect.Zero)
    assertThat(stability.currentFramingStatus.value).isEqualTo(FacePreviewFramingStatus.FaceTooSmall)

    state.onPreviewDisposed()

    assertThat(state.previewSize.value).isEqualTo(Size.Zero)
    assertThat(state.faceRect.value).isEqualTo(Rect.Zero)
    assertThat(stability.isStill.value).isFalse()
    assertThat(stability.currentFramingStatus.value).isNull()
  }

  @Test
  fun resetStability_afterError_resumesAndResetsOnAnalysisThread() {
    var resetCount = 0
    val expected = IllegalStateException("expected")
    val state = FacePreviewState(
      stability = object : FacePreviewStability {
        override fun onFrame(frame: FacePreviewAnalysisFrame): Boolean {
          return false
        }

        override fun reset() {
          resetCount++
        }
      },
    )
    state.updatePreviewSize(IntSize(100, 100))
    state.stopDetectionAfterError(expected)

    state.resetStability()

    assertThat(resetCount).isEqualTo(0)
    assertThat(state.failure.value).isNull()
    assertThat(state.shouldDetectFace).isTrue()
    state.processFrame(Rect(10f, 20f, 30f, 40f))
    assertThat(resetCount).isEqualTo(1)
  }

  @Test
  fun retry_afterError_clearsFailureAndResumesOnAnalysisThread() {
    var resetCount = 0
    val expected = IllegalStateException("expected")
    val state = FacePreviewState(
      stability = object : FacePreviewStability {
        override fun onFrame(frame: FacePreviewAnalysisFrame): Boolean {
          return false
        }

        override fun reset() {
          resetCount++
        }
      },
    )
    state.updatePreviewSize(IntSize(100, 100))
    state.stopDetectionAfterError(expected)

    state.retry()

    assertThat(resetCount).isEqualTo(0)
    assertThat(state.failure.value).isNull()
    assertThat(state.shouldDetectFace).isTrue()
    state.processFrame(Rect(10f, 20f, 30f, 40f))
    assertThat(resetCount).isEqualTo(1)
  }

  @Test
  fun retry_withoutFailure_preservesStableResult() {
    val state = stateWithResult(true)
    state.updatePreviewSize(IntSize(100, 100))
    state.processFrame(Rect(10f, 20f, 30f, 40f))

    state.retry()

    assertThat(state.failure.value).isNull()
    assertThat(state.isStable.value).isTrue()
    assertThat(state.shouldDetectFace).isFalse()
  }

  @Test
  fun updateDetectorIdentity_newDetectorRestartsDetectionAfterError() {
    var resetCount = 0
    val expected = IllegalStateException("expected")
    val state = FacePreviewState(
      stability = object : FacePreviewStability {
        override fun onFrame(frame: FacePreviewAnalysisFrame): Boolean {
          return false
        }

        override fun reset() {
          resetCount++
        }
      },
    )
    state.updatePreviewSize(IntSize(100, 100))
    val firstDetector = Any()
    assertThat(state.updateDetectorIdentity(firstDetector)).isFalse()
    state.stopDetectionAfterError(expected)

    assertThat(state.updateDetectorIdentity(firstDetector)).isFalse()
    assertThat(state.failure.value).isSameInstanceAs(expected)
    assertThat(state.shouldDetectFace).isFalse()
    assertThat(state.updateDetectorIdentity(Any())).isTrue()
    assertThat(state.failure.value).isNull()
    assertThat(state.shouldDetectFace).isTrue()
    assertThat(resetCount).isEqualTo(0)

    state.processFrame(Rect(10f, 20f, 30f, 40f))
    assertThat(resetCount).isEqualTo(1)
  }

  @Test
  fun updateDetectorIdentity_equalButDistinctDetectorReportsChange() {
    val state = stateWithResult(false)
    val firstDetector = EqualDetectorIdentity(value = 1)
    val equalDetector = EqualDetectorIdentity(value = 1)

    assertThat(firstDetector).isEqualTo(equalDetector)
    assertThat(firstDetector).isNotSameInstanceAs(equalDetector)
    assertThat(state.updateDetectorIdentity(firstDetector)).isFalse()
    assertThat(state.updateDetectorIdentity(equalDetector)).isTrue()
  }

  @Test
  fun evaluateStability_transformTokenChangeResetsBeforeCurrentFrame() {
    val events = mutableListOf<String>()
    val state = FacePreviewState(
      stability = object : FacePreviewStability {
        override fun onFrame(frame: FacePreviewAnalysisFrame): Boolean {
          events += "frame"
          return false
        }

        override fun reset() {
          events += "reset"
        }
      },
    )
    state.updatePreviewSize(IntSize(100, 100))
    val firstToken = newTransformToken()
    val secondToken = newTransformToken()

    state.processFrame(Rect(10f, 20f, 30f, 40f), transformToken = firstToken)
    state.processFrame(Rect(10f, 20f, 30f, 40f), transformToken = firstToken)
    state.processFrame(Rect(10f, 20f, 30f, 40f), transformToken = secondToken)

    assertThat(events).containsExactly("reset", "frame", "frame", "reset", "frame").inOrder()
  }

  @Test
  fun resetStability_duringAnalysisDiscardsResultAndResetsOnNextAnalysisFrame() {
    val frameEntered = CountDownLatch(1)
    val releaseFrame = CountDownLatch(1)
    val callbackThreads = mutableListOf<Thread>()
    var resetCount = 0
    val state = FacePreviewState(
      stability = object : FacePreviewStability {
        override fun onFrame(frame: FacePreviewAnalysisFrame): Boolean {
          callbackThreads += Thread.currentThread()
          frameEntered.countDown()
          check(releaseFrame.await(5, TimeUnit.SECONDS))
          return true
        }

        override fun reset() {
          callbackThreads += Thread.currentThread()
          resetCount++
        }
      },
    )
    state.updatePreviewSize(IntSize(100, 100))
    val executor = Executors.newSingleThreadExecutor()

    try {
      val firstResult = executor.submit<FacePreviewAnalysisResult?> {
        state.processFrame(
          faceRect = Rect(10f, 20f, 30f, 40f),
          publish = false,
        )
      }
      assertThat(frameEntered.await(5, TimeUnit.SECONDS)).isTrue()

      state.resetStability()
      releaseFrame.countDown()

      assertThat(firstResult.get(5, TimeUnit.SECONDS)).isNull()
      assertThat(resetCount).isEqualTo(1)

      val secondResult = executor.submit<FacePreviewAnalysisResult?> {
        state.processFrame(
          faceRect = Rect(10f, 20f, 30f, 40f),
          publish = false,
        )
      }.get(5, TimeUnit.SECONDS)

      assertThat(secondResult?.isStable).isTrue()
      assertThat(resetCount).isEqualTo(2)
      assertThat(callbackThreads).hasSize(4)
      assertThat(callbackThreads.distinct()).hasSize(1)
    } finally {
      releaseFrame.countDown()
      executor.shutdownNow()
    }
  }

  @Test
  fun defaultStability_requireFocusedTrue_keepsDetectingUntilFocusedFrameArrives() {
    val clock = TestMonotonicClock()
    val stability = DefaultFacePreviewStability(
      timeSourceMillis = clock::now,
      sizeRatio = 0.3f,
      requiredStableDurationMillis = 300L,
      requireFocused = true,
    )
    val state = FacePreviewState(stability)
    state.updatePreviewSize(IntSize(100, 100))
    val faceRect = Rect(30f, 30f, 70f, 70f)

    state.processFrame(faceRect = faceRect, focusState = CameraFocusState.Inactive)
    clock.advanceBy(300L)
    val inactiveResult = state.processFrame(faceRect = faceRect, focusState = CameraFocusState.Inactive)

    assertThat(inactiveResult?.isStable).isFalse()
    assertThat(state.isStable.value).isFalse()
    assertThat(state.shouldDetectFace).isTrue()
    assertThat(state.faceRect.value).isEqualTo(faceRect)
    assertThat(stability.isStill.value).isTrue()
    assertThat(stability.currentFramingStatus.value).isEqualTo(FacePreviewFramingStatus.FaceSuitable)

    clock.advanceBy(16L)
    assertThat(state.processFrame(faceRect = faceRect, focusState = CameraFocusState.Scanning)?.isStable).isFalse()
    clock.advanceBy(16L)
    assertThat(state.processFrame(faceRect = faceRect, focusState = CameraFocusState.Unfocused)?.isStable).isFalse()

    clock.advanceBy(16L)
    val focusedResult = state.processFrame(faceRect = faceRect, focusState = CameraFocusState.Focused)

    assertThat(focusedResult?.isStable).isTrue()
    assertThat(state.isStable.value).isTrue()
    assertThat(state.shouldDetectFace).isFalse()
    assertThat(state.faceRect.value).isEqualTo(Rect.Zero)
  }

  @Test
  fun defaultStability_requireFocusedTrue_unsupportedCameraBecomesStableWithoutFocusWait() {
    val clock = TestMonotonicClock()
    val stability = DefaultFacePreviewStability(
      timeSourceMillis = clock::now,
      sizeRatio = 0.3f,
      requiredStableDurationMillis = 300L,
      requireFocused = true,
    )
    val state = FacePreviewState(stability)
    state.updatePreviewSize(IntSize(100, 100))
    val faceRect = Rect(30f, 30f, 70f, 70f)

    assertThat(state.processFrame(faceRect = faceRect, focusState = CameraFocusState.Unsupported)?.isStable).isFalse()
    clock.advanceBy(300L)
    val result = state.processFrame(faceRect = faceRect, focusState = CameraFocusState.Unsupported)

    assertThat(result?.isStable).isTrue()
    assertThat(state.isStable.value).isTrue()
    assertThat(state.shouldDetectFace).isFalse()
    assertThat(state.faceRect.value).isEqualTo(Rect.Zero)
  }
}

private fun FacePreviewState.processFrame(
  faceRect: Rect,
  imageFaceRect: Rect = faceRect,
  focusState: CameraFocusState = CameraFocusState.Inactive,
  transformToken: CameraFrameTransformToken? = null,
  publish: Boolean = true,
): FacePreviewAnalysisResult? {
  return withAnalysisSession { generation, previewSize ->
    val evaluation = evaluateStability(
      generation = generation,
      transformToken = transformToken,
      frame = syntheticFrame(faceRect, previewSize, imageFaceRect, focusState),
    ) ?: return@withAnalysisSession null
    val result = completeFrameAnalysis(evaluation) ?: return@withAnalysisSession null
    if (publish) check(publishAnalysisResult(result))
    result
  }
}

private data class EqualDetectorIdentity(
  val value: Int,
)
