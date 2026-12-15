# Changelog

## 2.0.1

### 🐛 Bug Fixes

- **升级 `compose-camera` 至 `2.0.3`**：修复相机重连过渡期间重复回调同一相机错误的问题。

## 2.0.0

### ⚠️ Breaking Changes

- **升级 `compose-camera` 至 `2.0.2`**：公开枚举 `CameraLens`、`CameraMirrorMode` 和 `CameraPreviewException.Reason` 的成员命名统一改为 `PascalCase`（如 `CameraMirrorMode.AUTO` 改为 `CameraMirrorMode.Auto`）。
- **升级 `face-detector` 至 `2.0.0`**：`FaceDetector.close()` 重命名为 `FaceDetector.release()`，调用方需改用 `release()`，自定义实现和测试替身需改为实现 `release()` 并重新编译。
- **`FacePreviewView` 的 `overlay` 签名改为 `@Composable BoxScope.() -> Unit`**：同时预览容器不再向子组件传递最小尺寸约束，原先依赖父布局拉伸铺满预览区域的自定义覆盖层请显式添加 `Modifier.matchParentSize()`。

### ✨ Improvements

- **`FacePreviewView` 新增 `displayRotation` 参数**：默认为 `null` 以自动跟随当前显示器方向，也可传入 `Surface.ROTATION_*` 覆盖系统显示方向。
- **`DefaultFacePreviewStability` 新增 `requireFocused` 参数**：默认为 `false`；设为 `true` 时要求当前帧已合焦（`CameraFocusState.Focused`）才判定稳定，不支持对焦的摄像头（`CameraFocusState.Unsupported`）直接放行。
- **`DefaultFacePreviewStability` 默认静止判定时长调整为 `300` 毫秒**：`requiredStableDurationMillis` 默认值由 `500L` 调整为 `300L`，需要保持原判定时长时可显式传入 `500L`。
- **支持通过 JitPack 引入**：使用 `com.github.zj565061763:compose-face-preview` 坐标，版本号填写 Git 标签。

### 🐛 Bug Fixes

- **修复预览采样模式暂停后主线程死循环**：使用 `FacePreviewFrameSource.PreviewSampled` 时，达到稳定状态或因分析故障暂停采样后不再触发主线程死循环。
- **修复预览未镜像时 `isStableFrameMirrored` 不生效**：预览画面本身未镜像时，传入 `isStableFrameMirrored = true` 也会对输出的稳定帧图片应用水平镜像。
- **修复 `DefaultFacePreviewStability` 边距阈值不包含边界值的问题**：人脸边距恰好等于 `horizontalMarginRatio` 或 `verticalMarginRatio`（如阈值设为 `0f` 时贴边）也可判定为 `FacePreviewFramingStatus.FaceSuitable`。
- **修复 `DefaultFacePreviewStability` 状态跨线程更新问题**：`isStill` 和 `currentFramingStatus` 改为在主线程与 `FacePreviewState` 同步更新。
- **修复 `kotlin_module` 文件名冲突**：此前 AAR 中的 `META-INF/lib_release.kotlin_module` 可能与其他库重名，现改为 `META-INF/com.sd.lib.compose.facepreview_release.kotlin_module`。
- **修复 Maven POM 的源码检出地址**：使 Maven SCM 工具可通过 HTTPS 从 GitHub 检出源码。

### Migration

```kotlin
// 1.0.0-alpha01
FacePreviewView(
  faceDetector = detector,
  mirrorMode = CameraMirrorMode.AUTO,
  onStableFrame = { frame -> /* ... */ },
  overlay = {
    CustomOverlay()
  },
)
detector.close()

// 2.0.0
FacePreviewView(
  faceDetector = detector,
  mirrorMode = CameraMirrorMode.Auto,
  onStableFrame = { frame -> /* ... */ },
  overlay = {
    // overlay 现位于 BoxScope 中且不再被父容器最小约束拉伸，需铺满预览区域时显式指定 matchParentSize()
    CustomOverlay(modifier = Modifier.matchParentSize())
  },
)
detector.release()
```
