package com.sd.lib.compose.facepreview

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import com.sd.lib.compose.camera.CameraFrame
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt
import android.graphics.Rect as AndroidRect

/** 将稳定相机帧转换为含完整图与扩张人脸图的 [FacePreviewFrame]，未复用临时 Bitmap 时自动回收 */
internal fun CameraFrame.createFacePreviewFrame(
  faceRect: RectF,
  previewMatrix: Matrix,
  isMirrored: Boolean,
  faceImageExpansionRatio: Float,
): FacePreviewFrame? {
  return when (this) {
    is CameraFrame.Preview -> {
      val bitmap = toBitmap() ?: return null
      var transferred = false
      try {
        val frame = bitmap.createFacePreviewFrame(
          faceRect = faceRect,
          previewMatrix = previewMatrix,
          isMirrored = isMirrored,
          faceImageExpansionRatio = faceImageExpansionRatio,
          ownsSourceBitmap = true,
        )
        transferred = frame?.image === bitmap
        frame
      } finally {
        if (!transferred) {
          bitmap.recycle()
        }
      }
    }
    is CameraFrame.PreviewSampled -> data.createFacePreviewFrame(
      faceRect = faceRect,
      previewMatrix = previewMatrix,
      isMirrored = isMirrored,
      faceImageExpansionRatio = faceImageExpansionRatio,
      ownsSourceBitmap = false,
    )
  }
}

/** 回调未能接收稳定帧时收回 Bitmap 所有权，再继续抛出原始异常 */
internal fun deliverStableFrame(
  frame: FacePreviewFrame,
  callback: (FacePreviewFrame) -> Unit,
) {
  try {
    callback(frame)
  } catch (error: Throwable) {
    frame.recycle()
    throw error
  }
}

/** 按预览方向矩阵生成完整帧图片与扩张后的人脸裁剪图片，任一步失败时回收已分配的新图片 */
internal fun Bitmap.createFacePreviewFrame(
  faceRect: RectF,
  previewMatrix: Matrix,
  isMirrored: Boolean,
  faceImageExpansionRatio: Float,
  ownsSourceBitmap: Boolean = false,
): FacePreviewFrame? {
  requireValidFaceImageExpansionRatio(faceImageExpansionRatio)
  val orientationMatrix = createPreviewOrientationMatrix(
    matrix = previewMatrix,
    isMirrored = isMirrored,
  ) ?: return null

  val image = cropAndOrientBitmap(
    cropBounds = RectF(0f, 0f, width.toFloat(), height.toFloat()),
    orientationMatrix = orientationMatrix,
    ownsSourceBitmap = ownsSourceBitmap,
  ) ?: return null
  val faceImage = try {
    cropAndOrientBitmap(
      cropBounds = faceRect.expandByRatio(faceImageExpansionRatio),
      orientationMatrix = orientationMatrix,
      ownsSourceBitmap = false,
    )
  } catch (error: Throwable) {
    if (image !== this) image.recycle()
    throw error
  }
  if (faceImage == null) {
    if (image !== this) image.recycle()
    return null
  }
  return FacePreviewFrame(
    image = image,
    faceImage = faceImage,
  )
}

/** 按预览方向矩阵裁剪并旋转指定区域图片 */
internal fun Bitmap.createFacePreviewBitmap(
  faceRect: RectF,
  previewMatrix: Matrix,
  isMirrored: Boolean,
): Bitmap? {
  val orientationMatrix = createPreviewOrientationMatrix(
    matrix = previewMatrix,
    isMirrored = isMirrored,
  ) ?: return null
  return cropAndOrientBitmap(
    cropBounds = faceRect,
    orientationMatrix = orientationMatrix,
    ownsSourceBitmap = false,
  )
}

/** 校验人脸裁剪扩张比例为有限非负数 */
internal fun requireValidFaceImageExpansionRatio(ratio: Float) {
  require(ratio.isFinite() && ratio >= 0f) { "faceImageExpansionRatio must be finite and non-negative." }
}

/** 裁剪并应用方向变换，不拥有源图所有权且 `createBitmap` 返回源图本身时复制独立副本 */
private fun Bitmap.cropAndOrientBitmap(
  cropBounds: RectF,
  orientationMatrix: Matrix,
  ownsSourceBitmap: Boolean,
): Bitmap? {
  val cropRect = cropBounds.toBitmapCrop(
    bitmapWidth = width,
    bitmapHeight = height,
  ) ?: return null
  val transformedBitmap = Bitmap.createBitmap(
    this,
    cropRect.left,
    cropRect.top,
    cropRect.width(),
    cropRect.height(),
    orientationMatrix,
    true,
  )
  return if (transformedBitmap === this && !ownsSourceBitmap) {
    checkNotNull(copy(config ?: Bitmap.Config.ARGB_8888, false))
  } else {
    transformedBitmap
  }
}

/** 以中心点为基准扩张，使宽和高分别增加指定比例 */
private fun RectF.expandByRatio(ratio: Float): RectF {
  val horizontalExpansion = width() * ratio / 2f
  val verticalExpansion = height() * ratio / 2f
  return RectF(
    left - horizontalExpansion,
    top - verticalExpansion,
    right + horizontalExpansion,
    bottom + verticalExpansion,
  )
}

/** 从预览矩阵中提取旋转并按 [isMirrored] 应用水平镜像，去掉预览容器引入的缩放和位移 */
private fun createPreviewOrientationMatrix(
  matrix: Matrix,
  isMirrored: Boolean,
): Matrix? {
  val values = FloatArray(9).also(matrix::getValues)
  val scaleX = sqrt(
    values[Matrix.MSCALE_X] * values[Matrix.MSCALE_X] +
      values[Matrix.MSKEW_Y] * values[Matrix.MSKEW_Y],
  )
  val scaleY = sqrt(
    values[Matrix.MSKEW_X] * values[Matrix.MSKEW_X] +
      values[Matrix.MSCALE_Y] * values[Matrix.MSCALE_Y],
  )
  if (!scaleX.isFinite() || !scaleY.isFinite() || scaleX <= 0f || scaleY <= 0f) return null

  val normalizedScaleX = values[Matrix.MSCALE_X] / scaleX
  val normalizedSkewX = values[Matrix.MSKEW_X] / scaleY
  val normalizedSkewY = values[Matrix.MSKEW_Y] / scaleX
  val normalizedScaleY = values[Matrix.MSCALE_Y] / scaleY
  val determinant = normalizedScaleX * normalizedScaleY - normalizedSkewX * normalizedSkewY
  val isMatrixMirrored = determinant < 0f
  val outputScaleX = if (isMatrixMirrored != isMirrored) -1f else 1f

  return Matrix().apply {
    setValues(
      floatArrayOf(
        normalizedScaleX * outputScaleX,
        normalizedSkewX * outputScaleX,
        0f,
        normalizedSkewY,
        normalizedScaleY,
        0f,
        0f,
        0f,
        1f,
      ),
    )
  }
}

/** 将浮点裁剪框向外取整并钳制到图片边界内，裁剪结果为空时返回 `null` */
private fun RectF.toBitmapCrop(
  bitmapWidth: Int,
  bitmapHeight: Int,
): AndroidRect? {
  if (bitmapWidth <= 0 || bitmapHeight <= 0) return null

  val left = floor(left.toDouble()).toInt().coerceIn(0, bitmapWidth)
  val top = floor(top.toDouble()).toInt().coerceIn(0, bitmapHeight)
  val right = ceil(right.toDouble()).toInt().coerceIn(0, bitmapWidth)
  val bottom = ceil(bottom.toDouble()).toInt().coerceIn(0, bitmapHeight)
  if (right <= left || bottom <= top) return null

  return AndroidRect(left, top, right, bottom)
}
