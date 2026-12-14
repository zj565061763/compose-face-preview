package com.sd.lib.compose.facepreview

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import com.google.common.truth.Truth.assertThat
import com.sd.lib.compose.camera.FrameProcessor
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import java.util.concurrent.Executor

@RunWith(JUnit4::class)
class FacePreviewViewTest {
  @Test
  fun createFacePreviewFrameProcessor_pausedIntervalDoesNotOverflowUptimeMillis() {
    val state = stateWithResult(true)
    val source = FacePreviewFrameSource.PreviewSampled(intervalMillis = 200L)

    val activeProcessor = createFacePreviewFrameProcessor(source, state) {} as FrameProcessor.PreviewSampled
    assertThat(activeProcessor.intervalMillis).isEqualTo(200L)

    check(
      state.publishAnalysisResult(
        FacePreviewAnalysisResult(
          generation = state.currentAnalysisGeneration,
          faceRect = Rect(10f, 10f, 50f, 50f),
          isStable = true,
        ),
      ),
    )
    val stablePausedProcessor = createFacePreviewFrameProcessor(source, state) {} as FrameProcessor.PreviewSampled
    val sampleUptimeMillis = 86_400_000L
    assertThat(stablePausedProcessor.intervalMillis).isEqualTo(PAUSED_SAMPLE_INTERVAL_MILLIS)
    assertThat(sampleUptimeMillis + stablePausedProcessor.intervalMillis).isGreaterThan(sampleUptimeMillis)

    state.resetStability()
    state.stopDetectionAfterError(IllegalStateException("failed"))
    val errorPausedProcessor = createFacePreviewFrameProcessor(source, state) {} as FrameProcessor.PreviewSampled
    assertThat(errorPausedProcessor.intervalMillis).isEqualTo(PAUSED_SAMPLE_INTERVAL_MILLIS)
    assertThat(sampleUptimeMillis + errorPausedProcessor.intervalMillis).isGreaterThan(sampleUptimeMillis)
  }

  @Test
  fun handlePreviewSizeChanged_sameSizeKeepsPendingFrameAndGeneration() {
    val queuedTasks = mutableListOf<Runnable>()
    val dispatcher = ConflatedExecutorDispatcher<AnalyzedFaceFrame>(
      executor = Executor(queuedTasks::add),
      onDispose = AnalyzedFaceFrame::recycle,
    )
    val state = stateWithResult(false)
    handlePreviewSizeChanged(state, dispatcher, IntSize(100, 100))
    val generation = state.currentAnalysisGeneration
    var delivered = false
    dispatcher.submit(
      value = analyzedFrame(generation),
      isCurrent = { state.isAnalysisGenerationCurrent(generation) },
    ) {
      delivered = true
    }

    handlePreviewSizeChanged(state, dispatcher, IntSize(100, 100))
    queuedTasks.single().run()

    assertThat(state.isAnalysisGenerationCurrent(generation)).isTrue()
    assertThat(delivered).isTrue()
  }

  @Test
  fun handlePreviewSizeChanged_newSizeClearsPendingFrameAndAdvancesGeneration() {
    val queuedTasks = mutableListOf<Runnable>()
    val dispatcher = ConflatedExecutorDispatcher<AnalyzedFaceFrame>(
      executor = Executor(queuedTasks::add),
      onDispose = AnalyzedFaceFrame::recycle,
    )
    val state = stateWithResult(false)
    handlePreviewSizeChanged(state, dispatcher, IntSize(100, 100))
    val generation = state.currentAnalysisGeneration
    var delivered = false
    dispatcher.submit(
      value = analyzedFrame(generation),
      isCurrent = { state.isAnalysisGenerationCurrent(generation) },
    ) {
      delivered = true
    }

    handlePreviewSizeChanged(state, dispatcher, IntSize(200, 100))
    queuedTasks.single().run()

    assertThat(state.previewSize.value).isEqualTo(Size(200f, 100f))
    assertThat(state.isAnalysisGenerationCurrent(generation)).isFalse()
    assertThat(delivered).isFalse()
  }

  @Test
  fun handlePreviewUnavailable_clearsPendingFrameAndResetsTracking() {
    val queuedTasks = mutableListOf<Runnable>()
    val dispatcher = ConflatedExecutorDispatcher<AnalyzedFaceFrame>(
      executor = Executor(queuedTasks::add),
      onDispose = AnalyzedFaceFrame::recycle,
    )
    val state = stateWithResult(false)
    state.updatePreviewSize(IntSize(100, 100))
    val generation = state.currentAnalysisGeneration
    var delivered = false
    dispatcher.submit(
      value = analyzedFrame(generation),
      isCurrent = { state.isAnalysisGenerationCurrent(generation) },
    ) {
      delivered = true
    }

    handlePreviewUnavailable(state, dispatcher)
    queuedTasks.single().run()

    assertThat(state.isAnalysisGenerationCurrent(generation)).isFalse()
    assertThat(delivered).isFalse()
  }
}

private fun analyzedFrame(generation: Long): AnalyzedFaceFrame {
  return AnalyzedFaceFrame(
    stateResult = FacePreviewAnalysisResult(
      generation = generation,
      faceRect = Rect(10f, 10f, 40f, 40f),
      isStable = false,
    ),
    transformToken = newTransformToken(),
    stableFrame = null,
  )
}
