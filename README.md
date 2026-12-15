# OM Tracker

使用手机**系统原生相机**录像的同时，通过低功耗蓝牙直连大疆 Osmo Mobile 云台，实现任意目标框选追踪与云台控制。

> [!WARNING]
> **设备兼容性说明**
> 本项目目前已在 **DJI Osmo Mobile SE** 与 **DJI Osmo Mobile 7**（搭配 Xiaomi 14 系统相机等环境）完成实机调试与测试。受不同机型系统相机界面布局、硬件编解码与各代云台固件协议差异影响，**无法保证在其他手机或云台型号上正常工作**。

## 为什么做这个应用

官方配套应用往往无法完整调用手机系统相机的全部镜头、色彩配置、4K60 / HDR 与防抖管线；而直接使用系统相机时，又失去了云台的智能跟随能力。

OM Tracker 以悬浮层的方式工作在系统相机之上：你可以继续使用系统相机本身进行拍摄和录像，只需在取景画面中随手框选任意物体，应用便会在端侧实时完成视觉追踪，并直接驱动云台平滑跟随。

## 界面预览

<table>
  <tr>
    <th align="center" width="25%">系统相机悬浮追踪</th>
    <th align="center" width="25%">状态总览</th>
    <th align="center" width="25%">智能追踪设置</th>
    <th align="center" width="25%">云台控制</th>
  </tr>
  <tr>
    <td align="center" width="25%"><img src="docs/images/tracking_camera.jpg" width="200" alt="系统相机悬浮追踪" /></td>
    <td align="center" width="25%"><img src="docs/images/home.jpg" width="200" alt="状态总览" /></td>
    <td align="center" width="25%"><img src="docs/images/tracking_settings.jpg" width="200" alt="智能追踪设置" /></td>
    <td align="center" width="25%"><img src="docs/images/gimbal_control.jpg" width="200" alt="云台控制" /></td>
  </tr>
</table>

## 使用说明与兼容型号

| 云台 | 状态 | 说明 |
|---|---|---|
| Osmo Mobile SE | 已实机验证 | 支持控制与框选跟随（横竖拍请双击云台物理切换键） |
| Osmo Mobile 7 | 已实机验证 | 支持连接、控制、软切横竖拍与框选跟随 |

- **连接与保活**：打开蓝牙并退出 DJI Mimo，点击状态页顶部卡片或「设置 → 扫描并连接云台」选择设备（自动过滤无关蓝牙设备）。验证姿态后由独立前台服务维持连接，支持启动与切回前台自动重连。
- **追踪建议**：推荐使用「运动敏捷 + 灵敏」以获得最低延迟与 45 Hz 推框；同时开启「动态节拍」与「4K 录像节能模式」时，稳定 22 fps、移动最高 30 fps（不影响相机自身录像帧率）。
- **长焦跟随**：系统相机 20:9 四档/五档倍率栏可自动识别当前焦段并补偿云台增益（白色为自动，点按切黄色手动，长按恢复自动）。
- **实验性 Mimo 引擎**：可在「跟随 → 视觉追踪引擎」中手动导入本机原版 Mimo 2.13.0 APK，无需安装 Mimo 或 Root，原有内置引擎可独立使用。

## 核心技术原理

OM Tracker 由三条并行流水线组成，全程在手机端侧离线运行：

### 1. 零拷贝 GPU 取景帧提取与预处理
- 通过 `MediaProjection` 会话复用（无需每次回相机重复弹窗）将屏幕画面直接输出到 OpenGL ES 3.0 离屏 `SurfaceTexture`，配合双 PBO 异步回读与 ARM64 NEON JNI 零拷贝张量转换，避免每帧整屏 CPU 拷贝。
- 在 GLSL 片元着色器内直接完成取景区域裁切、降采样，并实时擦除叠加在画面上的绿色追踪框以及系统相机自带的白/黄对焦框细线，防止追踪器发生自锁定或误锁。
- 结合系统前台应用检测与可配置的顶部状态条（HUD），离开系统相机时自动停止追踪并收起悬浮层，降低后台开销。

### 2. 双线程端侧视觉追踪与语义重检
- **主追踪**默认使用 ONNX Runtime。VitTrack 和 FEAR-XS 可在「高阶硬件加速」中开启 ncnn Vulkan FP16。此开关默认关闭，GPU 加载失败时回退到 INT8 CPU。VitTrack 和 FEAR-XS 仅在目标远离边缘、宽高比稳定且匹配度足够高时更新动态模板。
- **异步重检**先在目标丢失前的运动方向上搜索，再结合 416×416 INT8 YOLO11n 和可选的 MobileNetV3 语义特征比对。Mimo 使用自己的追踪和重识别。
- **温控**在系统报告严重发热时降低追踪帧率和 YOLO 校正频率，进一步升温时暂停跟随中的 YOLO 校正和深度特征更新。温度恢复后解除限制。

### 3. BLE 私有协议直连与云台闭环控制
- 通过 Android BLE GATT 直连云台通信特征，解析云台实时上传的姿态四元数与工作模式状态，自动适配横竖屏夹持方向与坐标轴映射。
- 追踪过程中向云台推送归一化目标框误差，根据场景调节发送节奏、中心死区、起步速度与响应增益。支持模式切换、保持模式回中、跟随和摇杆速度调节、自动校准与电机休眠唤醒。
- 追踪中同时按下拍摄键和切换键可以停止追踪。开启无障碍按键映射后，还可以分别触发系统相机快门和切换镜头。

## 构建说明

- 构建环境使用 JDK 17、Android SDK 37.0、NDK 27.3.13750724、CMake 3.22.1。最低支持 Android 10，目标架构为 `arm64-v8a`。
- 首次构建会从 GitHub 下载 ncnn 20261020 的 Android Vulkan 共享库，缓存在项目根目录的 `.ncnn-vulkan/`。
- 调试版使用独立包名 `com.liu233.omtracker.debug`，可以与发布版并存，需单独授权。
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
