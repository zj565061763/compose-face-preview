package com.sd.lib.compose.facepreview

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import com.sd.lib.compose.camera.CameraDevicesState
import com.sd.lib.compose.camera.CameraFrame
import com.sd.lib.compose.camera.CameraMirrorMode
import com.sd.lib.compose.camera.CameraPreview
import com.sd.lib.compose.camera.CameraPreviewState
import com.sd.lib.compose.camera.FrameProcessor
import com.sd.lib.compose.camera.rememberCameraDevicesState
import com.sd.lib.compose.camera.rememberCameraPreviewState
import com.sd.lib.facedetector.FaceDetector
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference

/**
 * 基于 [FaceDetector] 的人脸检测相机预览组件
 *
 * - 调用前需先取得 `android.permission.CAMERA` 权限。
 * - 按检测结果顺序选取第一个完全位于预览区域内的人脸并更新 [FacePreviewState.faceRect]，无符合条件的人脸时置空。
 * - 人脸首次达到稳定条件时暂停后续分析，并在主线程通过 [onStableFrame] 交付 [FacePreviewFrame]；调用 [FacePreviewState.resetStability] 可继续识别。
 * - [mirrorMode] 控制预览画面与人脸框坐标的镜像，[isStableFrameMirrored] 单独控制稳定帧图片是否镜像。
 * - [displayRotation] 为 `null` 时跟随当前显示器方向，也可传入 `Surface.ROTATION_*` 覆盖系统方向。
 * - [faceImageExpansionRatio] 控制 [FacePreviewFrame.faceImage] 相对检测框的宽高扩张比例，必须为有限非负数。
 * - 人脸分析异常会记录到 [FacePreviewState.failure] 并回调 [onError]，可通过更换 [faceDetector]、调用 [FacePreviewState.retry] 或 [FacePreviewState.resetStability] 恢复；相机异常也会回调 [onError]，可通过 [CameraPreviewState.retry] 恢复。
 */
@Composable
fun FacePreviewView(
  modifier: Modifier = Modifier,
  faceDetector: FaceDetector,
  state: FacePreviewState = rememberFacePreviewState(),
  cameraState: CameraPreviewState = rememberCameraPreviewState(),
  devicesState: CameraDevicesState = rememberCameraDevicesState(),
  cameraId: String? = null,
  mirrorMode: CameraMirrorMode = CameraMirrorMode.Auto,
  contentScale: ContentScale = ContentScale.Crop,
  displayRotation: Int? = null,
  frameSource: FacePreviewFrameSource = FacePreviewFrameSource.Preview,
  isStableFrameMirrored: Boolean = false,
  faceImageExpansionRatio: Float = DEFAULT_FACE_IMAGE_EXPANSION_RATIO,
  onError: (Throwable) -> Unit = {},
  onStableFrame: (FacePreviewFrame) -> Unit,
  overlay: @Composable BoxScope.() -> Unit = {
    FacePreviewRectView(
      modifier = Modifier.matchParentSize(),
      rect = state.faceRect.value,
    )
  },
) {
  requireValidFaceImageExpansionRatio(faceImageExpansionRatio)

  val mainExecutor = remember {
    val mainHandler = Handler(Looper.getMainLooper())
    Executor { command -> mainHandler.post(command) }
  }
  val frameDispatcher = remember(mainExecutor) {
    ConflatedExecutorDispatcher(
      executor = mainExecutor,
      onDispose = AnalyzedFaceFrame::recycle,
    )
  }
  val activeBinding = remember { AtomicReference<FacePreviewBinding?>(null) }
  val usesSampledFrames = frameSource is FacePreviewFrameSource.PreviewSampled
  val errorCallback by rememberUpdatedState(onError)
  val stableFrameCallback by rememberUpdatedState(onStableFrame)
  val previewResolution = cameraState.previewResolution.value
  val previewSizeChangedCallback = remember(state, frameDispatcher) {
    { size: IntSize -> handlePreviewSizeChanged(state, frameDispatcher, size) }
  }

  SideEffect {
    if (state.updateDetectorIdentity(faceDetector)) {
      frameDispatcher.clear()
    }
    activeBinding.set(
      FacePreviewBinding(
        faceDetector = faceDetector,
        isStableFrameMirrored = isStableFrameMirrored,
        faceImageExpansionRatio = faceImageExpansionRatio,
      ),
    )
  }

  LaunchedEffect(state, frameDispatcher, previewResolution) {
    if (previewResolution == IntSize.Zero) {
      handlePreviewUnavailable(state, frameDispatcher)
    }
  }

  // 坐标或稳定帧参数变化时清空待发布帧并重置未完成的稳定性累计
  DisposableEffect(
    state,
    cameraState,
    devicesState,
    cameraId,
    mirrorMode,
    contentScale,
    displayRotation,
    usesSampledFrames,
    isStableFrameMirrored,
    faceImageExpansionRatio,
  ) {
    onDispose {
      frameDispatcher.clear()
      state.resetTracking()
    }
  }

  DisposableEffect(state) {
    onDispose {
      activeBinding.set(null)
      frameDispatcher.clear()
      state.onPreviewDisposed()
    }
  }

  val frameCallback: (CameraFrame) -> Unit = remember(state, cameraState, frameDispatcher, mainExecutor, activeBinding) {
    frameCallback@{ frame ->
      val binding = activeBinding.get() ?: return@frameCallback
      val frameTransformToken = frame.transformToken
      if (!cameraState.isFrameTransformCurrent(frameTransformToken)) return@frameCallback

      state.withAnalysisSession { generation, previewSize ->
        val analyzedFrame = try {
          analyzeFrame(
            frame = frame,
            previewState = cameraState,
            faceDetector = binding.faceDetector,
            state = state,
            generation = generation,
            previewSize = previewSize,
            isStableFrameMirrored = binding.isStableFrameMirrored,
            faceImageExpansionRatio = binding.faceImageExpansionRatio,
          )
        } catch (error: Exception) {
          if (state.pauseForAnalysisError(generation)) {
            frameDispatcher.clear()
            mainExecutor.execute {
              if (!state.isAnalysisGenerationCurrent(generation)) return@execute
              if (!cameraState.isFrameTransformCurrent(frameTransformToken)) {
                state.resetTracking()
                return@execute
              }
              frameDispatcher.clear()
              state.stopDetectionAfterError(error)
              errorCallback(error)
            }
          }
          null
        } ?: return@withAnalysisSession

        frameDispatcher.submit(
          value = analyzedFrame,
          isCurrent = { state.isAnalysisGenerationCurrent(generation) },
        ) { currentResult ->
          if (!cameraState.isFrameTransformCurrent(currentResult.transformToken)) {
            state.resetTracking()
            return@submit
          }
          if (!state.publishAnalysisResult(currentResult.stateResult)) return@submit
          if (currentResult.stateResult.isStable) {
            frameDispatcher.clear()
            deliverStableFrame(currentResult.takeStableFrame(), stableFrameCallback)
          }
        }
      }
    }
  }

  val frameProcessor = createFacePreviewFrameProcessor(frameSource, state, frameCallback)

  Box(
    modifier = modifier
      .clipToBounds()
      .onSizeChanged(previewSizeChangedCallback),
  ) {
    CameraPreview(
      modifier = Modifier.matchParentSize(),
      state = cameraState,
      devicesState = devicesState,
      cameraId = cameraId,
      mirrorMode = mirrorMode,
      contentScale = contentScale,
      displayRotation = displayRotation,
      onError = { error -> errorCallback(error) },
      frameProcessor = frameProcessor,
    )

    overlay()
  }
}

private class FacePreviewBinding(
  val faceDetector: FaceDetector,
  val isStableFrameMirrored: Boolean,
  val faceImageExpansionRatio: Float,
)

/** 根据 [source] 创建帧处理器，稳定或故障暂停时拉长采样间隔以停止截图并保留相机会话 */
internal fun createFacePreviewFrameProcessor(
  source: FacePreviewFrameSource,
  state: FacePreviewState,
  onFrame: (CameraFrame) -> Unit,
): FrameProcessor {
  return when (source) {
    FacePreviewFrameSource.Preview -> FrameProcessor.Preview(onFrame)
    is FacePreviewFrameSource.PreviewSampled -> {
      val intervalMillis = if (state.isStable.value || state.failure.value != null) {
        PAUSED_SAMPLE_INTERVAL_MILLIS
      } else {
        source.intervalMillis
      }
      FrameProcessor.PreviewSampled(intervalMillis, onFrame)
    }
  }
}

/** 预览流不可用时清空待发布帧并重置未完成的跟踪状态 */
internal fun handlePreviewUnavailable(
  state: FacePreviewState,
  frameDispatcher: ConflatedExecutorDispatcher<AnalyzedFaceFrame>,
) {
  frameDispatcher.clear()
  state.resetTracking()
}

/** 预览布局尺寸变化时清空待发布帧、更新尺寸并重置未完成的跟踪状态 */
internal fun handlePreviewSizeChanged(
  state: FacePreviewState,
  frameDispatcher: ConflatedExecutorDispatcher<AnalyzedFaceFrame>,
  size: IntSize,
) {
  if (state.previewSize.value == size.toSize()) return

  frameDispatcher.clear()
  state.updatePreviewSize(size)
  state.resetTracking()
}

/** 暂停预览采样时使用的超长间隔，取 [Int.MAX_VALUE] 避免 `Handler.postDelayed` 时间相加溢出 */
internal const val PAUSED_SAMPLE_INTERVAL_MILLIS = Int.MAX_VALUE.toLong()

/** 默认人脸裁剪区域相对检测框的宽高扩张比例 */
private const val DEFAULT_FACE_IMAGE_EXPANSION_RATIO = 0.5f
