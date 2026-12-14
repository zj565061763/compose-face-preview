package com.sd.lib.compose.facepreview

import android.graphics.Bitmap

/**
 * 达到稳定条件时输出的人脸图片结果
 *
 * 图片已应用与预览一致的旋转及可选镜像，不包含覆盖层或外部修饰符内容；接收方使用完毕后必须调用 [recycle] 或分别回收。
 */
class FacePreviewFrame(
  /** 完整帧图片；原始预览帧不应用 `ContentScale` 裁剪，预览采样帧已裁到预览区域 */
  val image: Bitmap,
  /** 按 `faceImageExpansionRatio` 扩张后裁剪的人脸区域图片，超出原图边界的部分裁到边界 */
  val faceImage: Bitmap,
) {
  /** 回收 [image] 和 [faceImage] */
  fun recycle() {
    image.recycle()
    if (faceImage !== image) {
      faceImage.recycle()
    }
  }
}
