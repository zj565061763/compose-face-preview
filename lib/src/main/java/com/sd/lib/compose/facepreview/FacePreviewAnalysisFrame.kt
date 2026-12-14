package com.sd.lib.compose.facepreview

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.sd.lib.compose.camera.CameraFrame

/** 传给 [FacePreviewStability.onFrame] 的单帧分析数据 */
interface FacePreviewAnalysisFrame {
  /** 当前相机帧，仅可在 `onFrame` 回调期间读取，调用方不得保存、关闭或回收 */
  val cameraFrame: CameraFrame

  /** 相机帧顺时针旋转到正立显示所需的角度，预览采样帧固定为 `0` */
  val rotationDegrees: Int

  /** 相机帧像素坐标系下的人脸框，无完全位于预览区域内的人脸时为 [Rect.Zero] */
  val imageFaceRect: Rect

  /** 预览布局像素坐标系下的人脸框，无完全位于预览区域内的人脸时为 [Rect.Zero] */
  val faceRect: Rect

  /** 预览布局像素尺寸 */
  val previewSize: Size
}

internal class CameraFacePreviewAnalysisFrame(
  override val cameraFrame: CameraFrame,
  override val rotationDegrees: Int,
  override val imageFaceRect: Rect,
  override val faceRect: Rect,
  override val previewSize: Size,
) : FacePreviewAnalysisFrame
