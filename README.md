# OM Tracker

使用手机**系统原生相机**录像的同时，通过低功耗蓝牙直连大疆 Osmo Mobile 云台，实现任意目标框选追踪与云台控制。

> [!WARNING]
> **设备兼容性说明**
> 本项目目前仅在 **Xiaomi 14 + DJI Osmo Mobile SE** 组合下完成实机调试与验证。受不同机型系统相机界面布局、硬件编解码/NNAPI 驱动以及各代 Osmo Mobile 固件协议差异影响，**无法保证在其他手机或云台型号上正常工作**。

## 为什么做这个应用

官方配套应用往往无法完整调用手机系统相机的全部镜头、色彩配置、4K60 / HDR 与防抖管线；而直接使用系统相机时，又失去了云台的智能跟随能力。

OM Tracker 以悬浮层的方式工作在系统相机之上：你可以继续使用系统相机本身进行拍摄和录像，只需在取景画面中随手框选任意物体，应用便会在端侧实时完成视觉追踪，并直接驱动云台平滑跟随。

## 界面预览

<table>
  <tr>
    <th align="center" width="25%">系统相机悬浮追踪</th>
    <th align="center" width="25%">主页状态总览</th>
    <th align="center" width="25%">智能追踪设置</th>
    <th align="center" width="25%">云台控制</th>
  </tr>
  <tr>
    <td align="center" width="25%"><img src="docs/images/tracking_camera.jpg" width="200" alt="系统相机悬浮追踪" /></td>
    <td align="center" width="25%"><img src="docs/images/home.jpg" width="200" alt="主页状态总览" /></td>
    <td align="center" width="25%"><img src="docs/images/tracking_settings.jpg" width="200" alt="智能追踪设置" /></td>
    <td align="center" width="25%"><img src="docs/images/gimbal_control.jpg" width="200" alt="云台控制" /></td>
  </tr>
</table>

## 核心技术原理

OM Tracker 由三条并行流水线组成，全程在手机端侧离线运行：

### 1. 零拷贝 GPU 取景帧提取与预处理
- 通过 `MediaProjection` 会话复用（无需每次回相机重复弹窗）将屏幕画面直接输出到 OpenGL ES 3.0 离屏 `SurfaceTexture`，配合双 PBO 异步回读与 ARM64 NEON JNI 零拷贝张量转换，避免每帧整屏 CPU 拷贝。
- 在 GLSL 片元着色器内直接完成取景区域裁切、降采样，并实时擦除叠加在画面上的绿色追踪框以及系统相机自带的白/黄对焦框细线，防止追踪器发生自锁定或误锁。
- 结合系统前台应用检测与可配置的顶部状态条（HUD），离开系统相机时自动停止追踪并收起悬浮层，降低后台开销。

### 2. 双线程端侧视觉追踪、语义重检与温控保护
- **高频主追踪线程**：内置 `VitTrack`、`FEAR-XS`、`NanoTrack v3` 单目标追踪引擎，默认运行 INT8 量化模型（ONNX Runtime + XNNPACK），并支持手动开启 **NCNN Vulkan FP16** GPU 硬件推理；配合 One-Euro 低延迟滤波、云台 IMU 惯性前馈与动态模板安全内区门控，兼顾 60 fps 流畅度与长跟拍抗漂移。
- **异步重检线程**：目标短暂遮挡或出画后，由独立后台线程结合消失前速度方向优先探针、416×416 INT8 `YOLO11n` 检测与轻量化 `MobileNetV3` 深度语义特征比对，在目标重回视野后自动重新接管。
- **智能温控保护**：监听系统 `PowerManager` 热状态，平时满帧运行，仅在机身接近过热时平滑降拍并拉长后台辅助间隔，降温后自动恢复全速。

### 3. BLE 私有协议直连与云台闭环控制
- 通过 Android BLE GATT 直连云台通信特征（支持启动与断链自动重连），实时解析姿态四元数、工作模式与电池电量/温度遥测，自动适配横竖屏夹持方向与坐标轴映射。
- 追踪过程中以约 45 Hz 频率推送带速度前馈的归一化目标框误差，叠加死区、起步缓入斜坡与响应增益调节；支持 4 种云台模式（俯仰锁定 / 云台跟随 / FPV / 旋转拍摄）、保持模式回中、水平微调、跟随/摇杆速度与反向设置、自动校准及电机休眠唤醒。
- 可选无障碍手柄按键映射：支持云台物理拍摄键触发系统相机快门/录像、切换键翻转前后镜头，以及追踪中**同时按下录制键 + 切换键**一键停止追踪。

## 构建说明

- 构建环境：JDK 17、Android SDK (`compileSdk 36`, `minSdk 29`, `arm64-v8a`)、Android NDK 与 CMake（首次构建会自动下载并缓存 `ncnn` Android Vulkan 动态库）。
- 本地构建：
  ```bash
  ./gradlew :app:assembleRelease
  ```
- 发布版本通过 GitHub Actions 自动签名构建；如需在本地使用正式密钥签名，请在项目根目录创建 `keystore.properties`（已列入 `.gitignore`）：
  ```properties
  storeFile=/path/to/release.jks
  storePassword=...
  keyAlias=...
  keyPassword=...
  ```

## 第三方开源组件

- [Miuix](https://github.com/compose-miuix-ui/miuix) — 本应用界面基于 Miuix（Compose Multiplatform UI 组件库）构建
- [ONNX Runtime](https://github.com/microsoft/onnxruntime) — 端侧模型推理与 XNNPACK / NNAPI 硬件加速
- [ncnn](https://github.com/Tencent/ncnn) — 可选 Vulkan FP16 GPU 端侧推理引擎
- [OpenCV Zoo](https://github.com/opencv/opencv_zoo) — VitTrack / NanoTrack 轻量化视觉追踪模型
- [FEARTracker](https://github.com/PinataFarms/FEARTracker) — FEAR-XS 轻量级纯 CNN 追踪模型
- [Ultralytics YOLO11](https://github.com/ultralytics/ultralytics) — 目标检测与重检模型（AGPL-3.0）

## 开源协议与免责声明

- 本项目采用 [GNU Affero General Public License v3.0 (AGPL-3.0)](LICENSE) 协议开源。
- 本项目为个人非商业开源作品，与大疆（DJI）无任何关联、背书或授权关系。`DJI`、`Osmo Mobile` 等名称均为其各自所有者的注册商标，仅用于说明兼容设备。
- 仓库内全部客户端代码均为独立实现，不包含任何官方闭源程序或专有模型。使用本项目产生的一切设备控制行为及风险由使用者自行承担。
