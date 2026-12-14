package com.sd.lib.compose.facepreview

import android.graphics.RectF
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.sd.lib.compose.camera.CameraFrame
import com.sd.lib.compose.camera.CameraFrameTransformToken
import com.sd.lib.compose.camera.CameraPreviewState
import com.sd.lib.facedetector.FaceDetector

/** 执行单帧人脸检测、预览坐标映射、稳定性判定与稳定帧切图，会话或预览变换失效时返回 `null` */
internal fun analyzeFrame(
  frame: CameraFrame,
  previewState: CameraPreviewState,
  faceDetector: FaceDetector,
  state: FacePreviewState,
  generation: Long,
  previewSize: Size,
  isStableFrameMirrored: Boolean,
  faceImageExpansionRatio: Float,
): AnalyzedFaceFrame? {
  if (previewState.createTransformToPreview(frame) == null) return null
  val rotationDegrees = frame.rotationDegrees
  val detections = when (frame) {
    is CameraFrame.Preview -> faceDetector.detect(
      nv21 = frame.data,
      width = frame.width,
      height = frame.height,
      rotationDegrees = rotationDegrees,
    )
    is CameraFrame.PreviewSampled -> faceDetector.detect(frame.data, rotationDegrees)
  }

  if (!state.isAnalysisActive(generation)) return null
  // 推理期间预览可能已重绑，重新获取变换矩阵以丢弃过期帧
  val previewMatrix = previewState.createTransformToPreview(frame) ?: return null

  val faceCandidates = detections.map { detection ->
    val rawFaceRect = RectF(detection.faceBox)
    val previewFaceRect = RectF(rawFaceRect).apply { previewMatrix.mapRect(this) }
    DetectedFaceCandidate(
      rawFaceRect = rawFaceRect,
      previewFaceRect = previewFaceRect,
    )
  }

  val detectedFace = faceCandidates.firstFullyVisibleFace(previewSize)
  val analysisFrame = CameraFacePreviewAnalysisFrame(
    cameraFrame = frame,
    rotationDegrees = rotationDegrees,
    imageFaceRect = detectedFace?.rawFaceRect?.toComposeRect() ?: Rect.Zero,
    faceRect = detectedFace?.previewFaceRect?.toComposeRect() ?: Rect.Zero,
    previewSize = previewSize,
  )
  val evaluation = state.evaluateStability(
    generation = generation,
    transformToken = frame.transformToken,
    frame = analysisFrame,
  ) ?: return null

  val stableFrame = if (evaluation.isStable) {
    val face = checkNotNull(detectedFace) {
      "Stable analysis result does not contain a detected face."
    }
    checkNotNull(
      frame.createFacePreviewFrame(
        faceRect = face.rawFaceRect,
        previewMatrix = previewMatrix,
        isMirrored = isStableFrameMirrored,
        faceImageExpansionRatio = faceImageExpansionRatio,
      ),
    ) {
      "Failed to convert the stable camera frame to FacePreviewFrame."
    }
  } else {
    null
  }

  val stateResult = state.completeFrameAnalysis(evaluation)
  if (stateResult == null) {
    stableFrame?.recycle()
    return null
  }

  return AnalyzedFaceFrame(
    stateResult = stateResult,
    transformToken = frame.transformToken,
    stableFrame = stableFrame,
  )
}

internal data class DetectedFaceCandidate(
  val rawFaceRect: RectF,
  val previewFaceRect: RectF,
)

/** 返回按检测顺序第一个完全位于 [previewSize] 内的候选人脸 */
internal fun List<DetectedFaceCandidate>.firstFullyVisibleFace(
  previewSize: Size,
): DetectedFaceCandidate? {
  return firstOrNull { candidate -> candidate.previewFaceRect.isFullyVisibleIn(previewSize) }
}

/** 单帧分析产物，持有状态更新结果与待交付的稳定帧图片 */
internal class AnalyzedFaceFrame(
  val stateResult: FacePreviewAnalysisResult,
  val transformToken: CameraFrameTransformToken,
  stableFrame: FacePreviewFrame?,
) {
  private var _stableFrame = stableFrame

  /** 转移稳定帧图片的所有权，调用后内部不再持有引用 */
  fun takeStableFrame(): FacePreviewFrame {
    val frame = checkNotNull(_stableFrame) {
      "Stable analysis result does not contain a FacePreviewFrame."
    }
    _stableFrame = null
    return frame
  }

  /** 回收尚未转移给外部回调的稳定帧图片 */
  fun recycle() {
    _stableFrame?.recycle()
    _stableFrame = null
  }

  init {
    check(!stateResult.isStable || stableFrame != null) {
      "Stable analysis result must contain a FacePreviewFrame."
    }
  }
}

private fun RectF.toComposeRect(): Rect {
  return Rect(left = left, top = top, right = right, bottom = bottom)
}
