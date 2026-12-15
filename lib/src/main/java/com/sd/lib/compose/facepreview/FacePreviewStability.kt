package com.sd.lib.compose.facepreview

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.sd.lib.compose.camera.CameraFocusState
import kotlin.math.abs

/**
 * 判断连续人脸分析帧是否稳定
 *
 * [onFrame] 和 [reset] 在相机分析线程串行调用，线程实例可能随相机会话变化；同一个实例不能在多个预览间共享。
 */
interface FacePreviewStability {
  /**
   * 处理单帧并返回人脸是否稳定；当前帧无有效人脸时 [FacePreviewAnalysisFrame.faceRect] 为 [Rect.Zero]，返回值会被忽略。
   * 有效人脸帧返回 `true` 后停止后续分析，直到重置稳定状态。
   */
  fun onFrame(frame: FacePreviewAnalysisFrame): Boolean

  /** 清空跨帧累计的稳定性状态 */
  fun reset()
}

/** 人脸静止后计算的取景状态 */
enum class FacePreviewFramingStatus {
  /** 人脸尺寸过小 */
  FaceTooSmall,

  /** 人脸尺寸过大，无法同时满足对应方向的两侧边距要求 */
  FaceTooLarge,

  /** 人脸尺寸合适，但位置过于靠近预览边缘 */
  FaceTooCloseToEdge,

  /** 人脸尺寸和位置均合适 */
  FaceSuitable,
}

/** 基于人脸尺寸、预览边距、持续静止条件及可选对焦状态判断稳定性的默认实现，人脸先静止后才计算 [currentFramingStatus] */
class DefaultFacePreviewStability internal constructor(
  /** 人脸框宽高占预览宽高比例中较大值的最小阈值 */
  val sizeRatio: Float = DEFAULT_SIZE_RATIO,
  /** 人脸框左、右边距占预览宽度的最小比例 */
  val horizontalMarginRatio: Float = DEFAULT_HORIZONTAL_MARGIN_RATIO,
  /** 人脸框上、下边距占预览高度的最小比例 */
  val verticalMarginRatio: Float = DEFAULT_VERTICAL_MARGIN_RATIO,
  requiredStableDurationMillis: Long = DEFAULT_REQUIRED_STABLE_DURATION_MILLIS,
  maxCenterMovementRatio: Float = DEFAULT_MAX_CENTER_MOVEMENT_RATIO,
  maxSizeChangeRatio: Float = DEFAULT_MAX_SIZE_CHANGE_RATIO,
  /** 判定稳定时是否要求相机已合焦，不支持对焦时直接放行 */
  val requireFocused: Boolean = DEFAULT_REQUIRE_FOCUSED,
  timeSourceMillis: () -> Long,
) : FacePreviewStability {

  /**
   * 创建默认稳定性算法实例
   *
   * @param sizeRatio 人脸框宽高占预览宽高比例中较大值的最小阈值，默认 `0.1f`
   * @param horizontalMarginRatio 人脸框左、右边距占预览宽度的最小比例，默认 `0.01f`
   * @param verticalMarginRatio 人脸框上、下边距占预览高度的最小比例，默认 `0.01f`
   * @param requiredStableDurationMillis 判定人脸静止所需的持续时长（毫秒），默认 `300L`
   * @param maxCenterMovementRatio 相对静止锚点框宽高允许的中心点最大偏移比例，默认 `0.1f`
   * @param maxSizeChangeRatio 相对静止锚点框宽高允许的尺寸最大变化比例，默认 `0.1f`
   * @param requireFocused 判定稳定时是否要求相机已合焦（[CameraFocusState.Focused]，不支持对焦的 [CameraFocusState.Unsupported] 直接放行），默认 `false`
   */
  constructor(
    sizeRatio: Float = DEFAULT_SIZE_RATIO,
    horizontalMarginRatio: Float = DEFAULT_HORIZONTAL_MARGIN_RATIO,
    verticalMarginRatio: Float = DEFAULT_VERTICAL_MARGIN_RATIO,
    requiredStableDurationMillis: Long = DEFAULT_REQUIRED_STABLE_DURATION_MILLIS,
    maxCenterMovementRatio: Float = DEFAULT_MAX_CENTER_MOVEMENT_RATIO,
    maxSizeChangeRatio: Float = DEFAULT_MAX_SIZE_CHANGE_RATIO,
    requireFocused: Boolean = DEFAULT_REQUIRE_FOCUSED,
  ) : this(
    sizeRatio = sizeRatio,
    horizontalMarginRatio = horizontalMarginRatio,
    verticalMarginRatio = verticalMarginRatio,
    requiredStableDurationMillis = requiredStableDurationMillis,
    maxCenterMovementRatio = maxCenterMovementRatio,
    maxSizeChangeRatio = maxSizeChangeRatio,
    requireFocused = requireFocused,
    timeSourceMillis = ::monotonicTimeMillis,
  )

  private val _tracker = FaceStabilityTracker(
    requiredStableDurationMillis = requiredStableDurationMillis,
    maxCenterMovementRatio = maxCenterMovementRatio,
    maxSizeChangeRatio = maxSizeChangeRatio,
    monotonicTimeMillis = timeSourceMillis,
  )

  private val _isStill = mutableStateOf(false)
  private val _currentFramingStatus = mutableStateOf<FacePreviewFramingStatus?>(null)

  private var _deferStatePublish = false
  private var _trackedFramingStatus: FacePreviewFramingStatus? = null
  private var _pendingSnapshot: DefaultStabilitySnapshot? = null

  /** 人脸框是否满足持续静止时长要求，无有效人脸或重置后为 `false` */
  val isStill: State<Boolean> = _isStill

  /** 最近一次人脸静止时计算的取景状态，无有效人脸或重置后为 `null`，未静止的有效人脸帧保持上次结果 */
  val currentFramingStatus: State<FacePreviewFramingStatus?> = _currentFramingStatus

  override fun onFrame(frame: FacePreviewAnalysisFrame): Boolean {
    val faceRect = frame.faceRect
    val previewSize = frame.previewSize

    val calculatedSizeRatio = calculateSizeRatio(faceRect, previewSize)
    val calculatedMarginRatio = calculateMarginRatio(faceRect, previewSize)
    val calculatedIsStill: Boolean
    val calculatedFramingStatus: FacePreviewFramingStatus?

    if (calculatedSizeRatio == null || calculatedMarginRatio == null) {
      _tracker.reset()
      calculatedIsStill = false
      calculatedFramingStatus = null
    } else {
      calculatedIsStill = _tracker.update(faceRect)
      calculatedFramingStatus = if (calculatedIsStill) {
        calculateStatus(calculatedSizeRatio, calculatedMarginRatio)
      } else {
        _trackedFramingStatus
      }
    }

    _trackedFramingStatus = calculatedFramingStatus
    val snapshot = DefaultStabilitySnapshot(
      isStill = calculatedIsStill,
      framingStatus = calculatedFramingStatus,
    )
    if (_deferStatePublish) {
      _pendingSnapshot = snapshot
    } else {
      publishSnapshot(snapshot)
    }

    val isFocusSatisfied = !requireFocused ||
      frame.cameraFrame.focusState.let { it == CameraFocusState.Focused || it == CameraFocusState.Unsupported }

    return calculatedIsStill &&
      calculatedFramingStatus == FacePreviewFramingStatus.FaceSuitable &&
      isFocusSatisfied
  }

  override fun reset() {
    _tracker.reset()
    _trackedFramingStatus = null
    _pendingSnapshot = null
    if (!_deferStatePublish) {
      clearPublishedState()
    }
  }

  /** 绑定到 [FacePreviewState] 后延迟由主线程随帧结果统一发布 UI 状态 */
  internal fun attachToPreviewState() {
    _deferStatePublish = true
  }

  /** 取出并清空待主线程发布的最新状态快照 */
  internal fun consumePendingSnapshot(): DefaultStabilitySnapshot? {
    return _pendingSnapshot.also { _pendingSnapshot = null }
  }

  /** 在主线程同步更新 [isStill] 和 [currentFramingStatus] */
  internal fun publishSnapshot(snapshot: DefaultStabilitySnapshot) {
    Snapshot.withMutableSnapshot {
      _isStill.value = snapshot.isStill
      _currentFramingStatus.value = snapshot.framingStatus
    }
  }

  /** 在主线程将已发布的静止与取景状态重置为初始值 */
  internal fun clearPublishedState() {
    Snapshot.withMutableSnapshot {
      _isStill.value = false
      _currentFramingStatus.value = null
    }
  }

  /** 按过小、四边达标、过大、靠边的顺序计算取景状态 */
  private fun calculateStatus(
    sizeRatio: Size,
    marginRatio: Rect,
  ): FacePreviewFramingStatus {
    if (sizeRatio.maxDimension < this.sizeRatio) return FacePreviewFramingStatus.FaceTooSmall

    val hasRequiredEdgeMargins = marginRatio.hasRequiredEdgeMargins(
      horizontalMarginRatio = horizontalMarginRatio,
      verticalMarginRatio = verticalMarginRatio,
    )
    if (hasRequiredEdgeMargins) return FacePreviewFramingStatus.FaceSuitable

    val maximumWidthRatio = 1f - horizontalMarginRatio * 2f
    val maximumHeightRatio = 1f - verticalMarginRatio * 2f
    return if (sizeRatio.width > maximumWidthRatio || sizeRatio.height > maximumHeightRatio) {
      FacePreviewFramingStatus.FaceTooLarge
    } else {
      FacePreviewFramingStatus.FaceTooCloseToEdge
    }
  }

  init {
    require(sizeRatio.isFinite() && sizeRatio >= 0f) { "sizeRatio must be finite and non-negative." }
    require(horizontalMarginRatio.isFinite() && horizontalMarginRatio >= 0f) { "horizontalMarginRatio must be finite and non-negative." }
    require(verticalMarginRatio.isFinite() && verticalMarginRatio >= 0f) { "verticalMarginRatio must be finite and non-negative." }
  }
}

internal data class DefaultStabilitySnapshot(
  val isStill: Boolean,
  val framingStatus: FacePreviewFramingStatus?,
)

/** 以锚点框为基准跟踪人脸连续静止时长 */
internal class FaceStabilityTracker(
  private val requiredStableDurationMillis: Long,
  private val maxCenterMovementRatio: Float,
  private val maxSizeChangeRatio: Float,
  private val monotonicTimeMillis: () -> Long = ::monotonicTimeMillis,
) {
  private var _anchor: Rect? = null
  private var _stableStartTimeMillis: Long? = null

  /** 更新当前人脸框，超出锚点阈值时重置锚点，持续静止达到要求时长后返回 `true` */
  fun update(current: Rect): Boolean {
    val currentTimeMillis = monotonicTimeMillis()
    val currentAnchor = _anchor
    if (currentAnchor == null || !current.isCloseTo(currentAnchor)) {
      _anchor = current
      _stableStartTimeMillis = currentTimeMillis
      return requiredStableDurationMillis == 0L
    }

    val stableStartTimeMillis = checkNotNull(_stableStartTimeMillis)
    return currentTimeMillis - stableStartTimeMillis >= requiredStableDurationMillis
  }

  /** 清空静止锚点和起始时间 */
  fun reset() {
    _anchor = null
    _stableStartTimeMillis = null
  }

  /** 判断当前框相对锚点框的中心偏移和尺寸变化是否都在阈值内 */
  private fun Rect.isCloseTo(anchor: Rect): Boolean {
    val centerIsStable = abs(center.x - anchor.center.x) <= anchor.width * maxCenterMovementRatio &&
      abs(center.y - anchor.center.y) <= anchor.height * maxCenterMovementRatio

    val sizeIsStable = abs(width - anchor.width) <= anchor.width * maxSizeChangeRatio &&
      abs(height - anchor.height) <= anchor.height * maxSizeChangeRatio

    return centerIsStable && sizeIsStable
  }

  init {
    require(requiredStableDurationMillis >= 0L) { "requiredStableDurationMillis must be non-negative." }
    require(maxCenterMovementRatio.isFinite() && maxCenterMovementRatio >= 0f) { "maxCenterMovementRatio must be finite and non-negative." }
    require(maxSizeChangeRatio.isFinite() && maxSizeChangeRatio >= 0f) { "maxSizeChangeRatio must be finite and non-negative." }
  }
}

/** 默认最小人脸尺寸比例阈值 */
private const val DEFAULT_SIZE_RATIO = 0.1f

/** 默认最小水平边距比例阈值 */
private const val DEFAULT_HORIZONTAL_MARGIN_RATIO = 0.01f

/** 默认最小垂直边距比例阈值 */
private const val DEFAULT_VERTICAL_MARGIN_RATIO = 0.01f

/** 默认持续静止判定时长（毫秒） */
private const val DEFAULT_REQUIRED_STABLE_DURATION_MILLIS = 300L

/** 默认中心点最大偏移比例阈值 */
private const val DEFAULT_MAX_CENTER_MOVEMENT_RATIO = 0.1f

/** 默认尺寸最大变化比例阈值 */
private const val DEFAULT_MAX_SIZE_CHANGE_RATIO = 0.1f

/** 默认是否要求相机已合焦后才判定稳定 */
private const val DEFAULT_REQUIRE_FOCUSED = false

/** 计算人脸框宽高占预览宽高的比例，输入无效时返回 `null` */
internal fun calculateSizeRatio(
  rect: Rect,
  size: Size,
): Size? {
  if (
    rect.isEmpty ||
    size.isEmpty() ||
    !rect.width.isFinite() ||
    !rect.height.isFinite() ||
    !size.width.isFinite() ||
    !size.height.isFinite()
  ) {
    return null
  }

  val widthRatio = rect.width / size.width
  val heightRatio = rect.height / size.height
  if (!widthRatio.isFinite() || !heightRatio.isFinite() || widthRatio <= 0f || heightRatio <= 0f) return null
  return Size(widthRatio, heightRatio)
}

/** 计算人脸框四边到预览边界的距离占预览宽高的比例，输入无效时返回 `null` */
internal fun calculateMarginRatio(
  rect: Rect,
  size: Size,
): Rect? {
  if (
    rect.isEmpty ||
    size.isEmpty() ||
    !rect.left.isFinite() ||
    !rect.top.isFinite() ||
    !rect.right.isFinite() ||
    !rect.bottom.isFinite() ||
    !rect.width.isFinite() ||
    !rect.height.isFinite() ||
    !size.width.isFinite() ||
    !size.height.isFinite()
  ) {
    return null
  }

  val leftRatio = rect.left / size.width
  val topRatio = rect.top / size.height
  val rightRatio = (size.width - rect.right) / size.width
  val bottomRatio = (size.height - rect.bottom) / size.height
  if (!leftRatio.isFinite() || !topRatio.isFinite() || !rightRatio.isFinite() || !bottomRatio.isFinite()) return null
  return Rect(leftRatio, topRatio, rightRatio, bottomRatio)
}

/** 判断四边边距比例是否均达到对应方向的最小阈值 */
internal fun Rect.hasRequiredEdgeMargins(
  horizontalMarginRatio: Float,
  verticalMarginRatio: Float,
): Boolean {
  return left >= horizontalMarginRatio &&
    right >= horizontalMarginRatio &&
    top >= verticalMarginRatio &&
    bottom >= verticalMarginRatio
}

private fun monotonicTimeMillis(): Long {
  return System.nanoTime() / 1_000_000L
}
