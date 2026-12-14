package com.sd.lib.compose.facepreview

/** 控制 [FacePreviewView] 的分析帧来源 */
sealed interface FacePreviewFrameSource {
  /** 使用相机原始 NV21 预览帧 */
  data object Preview : FacePreviewFrameSource

  /** 按固定时间间隔截取预览画面进行分析 */
  data class PreviewSampled(
    /** 采样间隔（毫秒），必须大于 `0` */
    val intervalMillis: Long,
  ) : FacePreviewFrameSource {
    init {
      require(intervalMillis > 0) { "intervalMillis must be greater than zero." }
    }

    companion object {
      /** 采样间隔为 200 毫秒的默认配置 */
      val Default = PreviewSampled(200)
    }
  }
}
