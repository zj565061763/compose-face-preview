// 使用实际依赖的采样器验证截图次数，不模拟其间隔判断逻辑
@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.sd.lib.compose.facepreview

import android.os.Handler
import android.os.Looper
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import com.sd.lib.compose.camera.CameraAnalysisExecutor
import com.sd.lib.compose.camera.CameraFrame
import com.sd.lib.compose.camera.FrameProcessor
import com.sd.lib.compose.camera.PreviewFrameSampler
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class FacePreviewSamplingTest {
  @Test
  fun sampledFrames_publishedStabilityPausesCaptureAndResetRestoresLatestInterval() {
    val state = createState()
    SampledCaptureHarness(state, initialIntervalMillis = 30L).use { harness ->
      harness.awaitCaptureCountAtLeast(1)

      lateinit var result: FacePreviewAnalysisResult
      onMainThread {
        result = checkNotNull(
          state.withAnalysisSession { generation, previewSize ->
            val evaluation = checkNotNull(
              state.evaluateStability(
                generation = generation,
                transformToken = null,
                frame = syntheticFrame(previewSize),
              ),
            )
            state.completeFrameAnalysis(evaluation)
          },
        )
        harness.updateProcessor(intervalMillis = 30L)
      }
      // 稳定结果在主线程发布前保持采样，允许过期结果被丢弃后继续跟踪
      val countBeforePublish = harness.captureCount
      harness.awaitCaptureCountAtLeast(countBeforePublish + 1)

      var pausedCount = 0
      onMainThread {
        check(state.publishAnalysisResult(result))
        harness.updateProcessor(intervalMillis = 30L)
        pausedCount = harness.captureCount
      }
      Thread.sleep(120L)
      assertThat(harness.captureCount).isEqualTo(pausedCount)

      onMainThread { harness.updateProcessor(intervalMillis = 40L) }
      Thread.sleep(120L)
      assertThat(harness.captureCount).isEqualTo(pausedCount)

      val resumeLatch = harness.expectNextCapture()
      onMainThread {
        harness.advanceClockBy(10_000L)
        state.resetStability()
        harness.updateProcessor(intervalMillis = 40L)
      }
      assertThat(resumeLatch.await(2, TimeUnit.SECONDS)).isTrue()
    }
  }

  @Test
  fun sampledFrames_failurePausesCaptureAndRetryOrDetectorChangeResumes() {
    val state = createState()
    SampledCaptureHarness(state, initialIntervalMillis = 30L).use { harness ->
      harness.awaitCaptureCountAtLeast(1)

      var pausedCount = 0
      onMainThread {
        state.stopDetectionAfterError(IllegalStateException("detection failed"))
        harness.updateProcessor(intervalMillis = 30L)
        pausedCount = harness.captureCount
      }
      Thread.sleep(120L)
      assertThat(harness.captureCount).isEqualTo(pausedCount)

      val retryLatch = harness.expectNextCapture()
      onMainThread {
        harness.advanceClockBy(10_000L)
        state.retry()
        harness.updateProcessor(intervalMillis = 30L)
      }
      assertThat(retryLatch.await(2, TimeUnit.SECONDS)).isTrue()

      onMainThread {
        state.stopDetectionAfterError(IllegalStateException("second failure"))
        harness.updateProcessor(intervalMillis = 30L)
        pausedCount = harness.captureCount
      }
      Thread.sleep(120L)
      assertThat(harness.captureCount).isEqualTo(pausedCount)

      val detectorSwitchLatch = harness.expectNextCapture()
      onMainThread {
        harness.advanceClockBy(10_000L)
        state.updateDetectorIdentity(Any())
        harness.updateProcessor(intervalMillis = 30L)
      }
      assertThat(detectorSwitchLatch.await(2, TimeUnit.SECONDS)).isTrue()
    }
  }
}

private class SampledCaptureHarness(
  private val state: FacePreviewState,
  initialIntervalMillis: Long,
) : AutoCloseable {
  private val _analysisExecutor = CameraAnalysisExecutor()
  private val _captureCount = AtomicInteger()
  private val _nextCaptureLatch = AtomicReference<CountDownLatch?>(null)
  private var _uptimeMillis = 0L
  private var _frameProcessor: FrameProcessor = createProcessor(initialIntervalMillis)
  private val _sampler = PreviewFrameSampler(
    frameProcessor = { _frameProcessor },
    captureFrame = {
      _captureCount.incrementAndGet()
      _nextCaptureLatch.getAndSet(null)?.countDown()
      null
    },
    analysisExecutor = _analysisExecutor,
    onError = { error -> throw error },
    mainHandler = Handler(Looper.getMainLooper()),
    uptimeMillis = { _uptimeMillis },
  )

  val captureCount: Int
    get() {
      return _captureCount.get()
    }

  fun advanceClockBy(millis: Long) {
    _uptimeMillis += millis
  }

  fun updateProcessor(intervalMillis: Long) {
    _frameProcessor = createProcessor(intervalMillis)
    _sampler.onProcessorUpdated()
  }

  fun expectNextCapture(): CountDownLatch {
    return CountDownLatch(1).also { _nextCaptureLatch.set(it) }
  }

  fun awaitCaptureCountAtLeast(target: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
    while (_captureCount.get() < target && System.nanoTime() < deadline) {
      Thread.sleep(10L)
    }
    assertThat(_captureCount.get()).isAtLeast(target)
  }

  override fun close() {
    onMainThread {
      _sampler.close()
    }
    _analysisExecutor.close()
  }

  private fun createProcessor(intervalMillis: Long): FrameProcessor {
    return createFacePreviewFrameProcessor(
      source = FacePreviewFrameSource.PreviewSampled(intervalMillis),
      state = state,
    ) {}
  }

  init {
    onMainThread {
      _sampler.start()
    }
  }
}

private fun createState(): FacePreviewState {
  return FacePreviewState(
    stability = object : FacePreviewStability {
      override fun onFrame(frame: FacePreviewAnalysisFrame): Boolean {
        return true
      }

      override fun reset() {}
    },
  ).also { state ->
    onMainThread {
      state.updatePreviewSize(IntSize(100, 100))
      state.updateDetectorIdentity(Any())
    }
  }
}

private fun syntheticFrame(previewSize: Size): FacePreviewAnalysisFrame {
  return object : FacePreviewAnalysisFrame {
    override val cameraFrame: CameraFrame
      get() {
        error("Synthetic frame does not contain a CameraFrame.")
      }
    override val rotationDegrees = 0
    override val imageFaceRect = Rect(20f, 20f, 60f, 60f)
    override val faceRect = imageFaceRect
    override val previewSize = previewSize
  }
}

private fun onMainThread(block: () -> Unit) {
  InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
}
