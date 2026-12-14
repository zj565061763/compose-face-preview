package com.sd.lib.compose.facepreview

import android.graphics.RectF
import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.toSize
import com.sd.lib.compose.camera.CameraFrameTransformToken
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/** 创建并按 [stability] 记住 [FacePreviewState]，同一个 [FacePreviewStability] 实例不能在多个状态间共享 */
@Composable
fun rememberFacePreviewState(
  stability: FacePreviewStability = remember { DefaultFacePreviewStability() },
): FacePreviewState {
  return remember(stability) { FacePreviewState(stability) }
}

/** [FacePreviewView] 的状态容器，每个正在组合的预览必须使用独立实例 */
@Stable
class FacePreviewState(
  /** 当前状态独占的稳定性判定算法 */
  val stability: FacePreviewStability,
) {
  private val _previewSize = mutableStateOf(Size.Zero)
  private val _faceRect = mutableStateOf(Rect.Zero)
  private val _isStable = mutableStateOf(false)
  private val _failure = mutableStateOf<Throwable?>(null)

  private val _previewSizeSnapshot = AtomicReference(Size.Zero)
  private val _analysisControl = AtomicReference(FacePreviewAnalysisControl())
  private val _analysisLock = ReentrantLock()

  private var _detectorIdentity: WeakReference<Any>? = null
  private var _hasDetectorIdentity = false

  private var _appliedGeneration = -1L
  private var _lastTransformToken: CameraFrameTransformToken? = null

  /** 预览区域的实际布局像素尺寸，未挂载或未完成测量时为 [Size.Zero] */
  val previewSize: State<Size> = _previewSize

  /** 预览布局坐标系下的人脸框，无完全可见人脸或已达到稳定状态时为 [Rect.Zero] */
  val faceRect: State<Rect> = _faceRect

  /** 人脸是否已达到稳定状态 */
  val isStable: State<Boolean> = _isStable

  /** 最近一次导致人脸分析暂停的异常，不包含相机错误 */
  val failure: State<Throwable?> = _failure

  /** 重置稳定状态并清除分析故障，使后续帧可以再次触发稳定回调 */
  @MainThread
  fun resetStability() {
    restartAnalysis()
  }

  /** 清除当前分析故障并恢复后续帧检测，无故障时不执行操作 */
  @MainThread
  fun retry() {
    if (_failure.value == null) return
    restartAnalysis()
  }

  /** 当前是否允许分析新帧，稳定或故障暂停后为 `false` */
  internal val shouldDetectFace: Boolean
    get() {
      return _analysisControl.get().shouldDetect
    }

  /** 当前分析会话版本号，重置或状态切换时递增 */
  internal val currentAnalysisGeneration: Long
    get() {
      return _analysisControl.get().generation
    }

  /** 判断指定 [generation] 是否仍为当前会话 */
  internal fun isAnalysisGenerationCurrent(generation: Long): Boolean {
    return _analysisControl.get().generation == generation
  }

  /** 判断指定 [generation] 是否仍处于可继续分析的活跃状态 */
  internal fun isAnalysisActive(generation: Long): Boolean {
    val control = _analysisControl.get()
    return control.generation == generation && control.shouldDetect && !control.isPausedByError
  }

  /** 尝试获取独占分析锁并读取当前有效会话与预览尺寸，锁忙碌或无需分析时跳过本帧 */
  internal fun <T> withAnalysisSession(
    block: (generation: Long, previewSize: Size) -> T?,
  ): T? {
    if (!_analysisLock.tryLock()) return null
    try {
      val control = _analysisControl.get()
      val previewSize = _previewSizeSnapshot.get()
      if (!control.shouldDetect || control.isPausedByError || previewSize.width <= 0f || previewSize.height <= 0f) {
        return null
      }
      return block(control.generation, previewSize)
    } finally {
      _analysisLock.unlock()
    }
  }

  /** 在分析锁内更新稳定性状态，会话切换或预览变换变化时先调用 [FacePreviewStability.reset] */
  internal fun evaluateStability(
    generation: Long,
    transformToken: CameraFrameTransformToken?,
    frame: FacePreviewAnalysisFrame,
  ): FacePreviewStabilityEvaluation? {
    if (!isAnalysisActive(generation)) return null

    val previousToken = _lastTransformToken
    val transformChanged = previousToken != null &&
      transformToken != null &&
      !previousToken.isSameTransform(transformToken)
    if (_appliedGeneration != generation || transformChanged) {
      stability.reset()
      _appliedGeneration = generation
    }
    _lastTransformToken = transformToken

    val stabilityReached = stability.onFrame(frame)
    val defaultSnapshot = (stability as? DefaultFacePreviewStability)?.consumePendingSnapshot()
    if (!isAnalysisActive(generation)) return null

    val isStable = !frame.faceRect.isEmpty && stabilityReached
    return FacePreviewStabilityEvaluation(
      generation = generation,
      faceRect = frame.faceRect,
      isStable = isStable,
      defaultStabilitySnapshot = defaultSnapshot,
    )
  }

  /** 提交单帧分析结果，达到稳定时原子停止当前会话的后续检测 */
  internal fun completeFrameAnalysis(
    evaluation: FacePreviewStabilityEvaluation,
  ): FacePreviewAnalysisResult? {
    while (true) {
      val current = _analysisControl.get()
      if (current.generation != evaluation.generation || !current.shouldDetect || current.isPausedByError) {
        return null
      }
      if (!evaluation.isStable) {
        return FacePreviewAnalysisResult(
          generation = evaluation.generation,
          faceRect = evaluation.faceRect,
          isStable = false,
          defaultStabilitySnapshot = evaluation.defaultStabilitySnapshot,
        )
      }
      val stopped = current.copy(shouldDetect = false)
      if (_analysisControl.compareAndSet(current, stopped)) {
        return FacePreviewAnalysisResult(
          generation = evaluation.generation,
          faceRect = evaluation.faceRect,
          isStable = true,
          defaultStabilitySnapshot = evaluation.defaultStabilitySnapshot,
        )
      }
    }
  }

  /** 分析线程出错后立即暂停当前会话，避免主线程处理前重复报错 */
  internal fun pauseForAnalysisError(generation: Long): Boolean {
    while (true) {
      val current = _analysisControl.get()
      if (current.generation != generation || !current.shouldDetect || current.isPausedByError) {
        return false
      }
      if (_analysisControl.compareAndSet(current, current.copy(shouldDetect = false))) {
        return true
      }
    }
  }

  /** 在主线程发布分析结果，会话已过期时丢弃并返回 `false` */
  internal fun publishAnalysisResult(result: FacePreviewAnalysisResult): Boolean {
    if (_analysisControl.get().generation != result.generation) return false
    _faceRect.value = if (result.isStable) Rect.Zero else result.faceRect
    _isStable.value = result.isStable
    if (stability is DefaultFacePreviewStability && result.defaultStabilitySnapshot != null) {
      stability.publishSnapshot(result.defaultStabilitySnapshot)
    }
    return true
  }

  /** 重置未完成的跟踪进度，已稳定的结果保持不变 */
  internal fun resetTracking() {
    if (_isStable.value) return

    val current = _analysisControl.get()
    updateAnalysisControl(
      shouldDetect = !current.isPausedByError,
      isPausedByError = current.isPausedByError,
    )
    _faceRect.value = Rect.Zero
    clearPublishedStabilityState()
  }

  /** 记录分析异常并暂停检测，等待显式重试、重置或更换检测器 */
  internal fun stopDetectionAfterError(error: Throwable) {
    updateAnalysisControl(shouldDetect = false, isPausedByError = true)
    _failure.value = error
    _faceRect.value = Rect.Zero
    _isStable.value = false
    clearPublishedStabilityState()
  }

  /** 记录检测器实例并在实例更换时清除分析故障、恢复未稳定的检测 */
  internal fun updateDetectorIdentity(detector: Any): Boolean {
    val previousDetector = _detectorIdentity?.get()
    if (_hasDetectorIdentity && previousDetector === detector) return false

    val detectorChanged = _hasDetectorIdentity
    _hasDetectorIdentity = true
    _detectorIdentity = WeakReference(detector)
    if (!detectorChanged) return false

    _failure.value = null
    if (!_isStable.value) {
      updateAnalysisControl(shouldDetect = true, isPausedByError = false)
      _faceRect.value = Rect.Zero
      clearPublishedStabilityState()
    }
    return true
  }

  /** 同步更新分析线程快照与 Compose 预览尺寸状态 */
  internal fun updatePreviewSize(size: IntSize) {
    val previewSize = size.toSize()
    _previewSizeSnapshot.set(previewSize)
    _previewSize.value = previewSize
  }

  /** 预览离开组合时清零尺寸并重置未完成的跟踪状态 */
  internal fun onPreviewDisposed() {
    updatePreviewSize(IntSize.Zero)
    resetTracking()
  }

  /** 递增会话版本号并更新检测控制状态 */
  private fun updateAnalysisControl(
    shouldDetect: Boolean,
    isPausedByError: Boolean,
  ) {
    while (true) {
      val current = _analysisControl.get()
      val updated = FacePreviewAnalysisControl(
        generation = current.generation + 1,
        shouldDetect = shouldDetect,
        isPausedByError = isPausedByError,
      )
      if (_analysisControl.compareAndSet(current, updated)) return
    }
  }

  /** 开启新一轮分析会话并清空已发布的人脸框、稳定状态和故障 */
  private fun restartAnalysis() {
    updateAnalysisControl(shouldDetect = true, isPausedByError = false)
    _failure.value = null
    _faceRect.value = Rect.Zero
    _isStable.value = false
    clearPublishedStabilityState()
  }

  /** 清空默认稳定性算法已发布的静止与取景状态 */
  private fun clearPublishedStabilityState() {
    if (stability is DefaultFacePreviewStability) {
      stability.clearPublishedState()
    }
  }

  init {
    if (stability is DefaultFacePreviewStability) {
      stability.attachToPreviewState()
    }
  }
}

private data class FacePreviewAnalysisControl(
  val generation: Long = 0L,
  val shouldDetect: Boolean = true,
  val isPausedByError: Boolean = false,
)

internal data class FacePreviewStabilityEvaluation(
  val generation: Long,
  val faceRect: Rect,
  val isStable: Boolean,
  val defaultStabilitySnapshot: DefaultStabilitySnapshot?,
)

internal data class FacePreviewAnalysisResult(
  val generation: Long,
  val faceRect: Rect,
  val isStable: Boolean,
  val defaultStabilitySnapshot: DefaultStabilitySnapshot? = null,
)

/** 判断非空有限矩形是否完全位于有效预览尺寸边界内 */
internal fun RectF.isFullyVisibleIn(size: Size): Boolean {
  return right > left &&
    bottom > top &&
    left.isFinite() &&
    top.isFinite() &&
    right.isFinite() &&
    bottom.isFinite() &&
    size.width.isFinite() &&
    size.height.isFinite() &&
    size.width > 0f &&
    size.height > 0f &&
    left >= 0f &&
    top >= 0f &&
    right <= size.width &&
    bottom <= size.height
}
