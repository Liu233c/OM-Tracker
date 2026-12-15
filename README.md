# OM Tracker

使用手机**系统原生相机**录像的同时，通过低功耗蓝牙直连大疆 Osmo Mobile 云台，实现任意目标框选追踪与云台控制。

> [!WARNING]
> **设备兼容性说明**
> 本项目目前已在 **DJI Osmo Mobile SE** 与 **DJI Osmo Mobile 7**（搭配 Xiaomi 14 系统相机等环境）完成实机调试与测试。受不同机型系统相机界面布局、硬件编解码与各代云台固件协议差异影响，**无法保证在其他手机或云台型号上正常工作**。

## 搜索和连接云台

1. 打开手机蓝牙，展开云台并退出 DJI Mimo 等占用云台的应用。首次使用请授予附近设备权限，Android 10 和 11 需要定位权限。
2. 点击首页状态卡或设置中的「扫描并连接云台」，在弹出的半屏列表中按型号与识别码点选云台（自动过滤无关蓝牙设备）。
3. 收到有效姿态后应用才会保存设备并开放控制。开启「自动重连云台」会在下次启动或切回前台时自动重连上次成功连接的云台。

连接验证成功后，应用用独立的前台服务保持蓝牙通信。无需启动相机或共享屏幕。通知栏和设置中都能断开连接。开启自动重连时，已连上的云台意外掉线后会自动重试。恢复连接后需要重新框选，防止旧目标带动云台。保活期间手机耗电会增加。

在普通跟随或俯仰锁定模式下明显歪斜时会暂停跟随，请检查夹持、轴臂活动范围和线缆。保活只维持通信，无法给已关机的云台开机，也不会自动退出电机保护或手动休眠。

| 云台 | 发现与识别 | 控制与框选追踪 |
|---|---|---|
| Osmo Mobile SE | 支持 | 已实机验证控制与跟随（横竖拍请双击云台物理切换键） |
| Osmo Mobile 7 | 支持 | 已实机验证连接、控制、软切横竖拍与跟随 |
| Osmo Mobile 7P、6 | 已通过名称识别测试 | 实验性兼容，待实测 |

不同固件、手机系统相机及硬件推理后端可能影响实际效果。

**横竖拍切换（实验）** 连接支持软切的型号（如 Osmo Mobile 7）后，在「云台 → 姿态与模式 → 横竖拍切换」或相机浮窗点击「转横／转竖」，手机夹会旋转。请先确认夹持牢固、周围无遮挡且线缆有足够余量。切换时会停止追踪并恢复自动坐标映射，到位后需重新框选。浮窗原有的「横／竖」仍用于调整坐标轴。

## 追踪灵敏度和 Mimo 模型

建议先选择「运动敏捷」并将响应速度设为「灵敏」。这个组合缩短了绿框和云台的启动延迟，按画面延迟补偿移动量，遇到停顿和反向运动时取消提前量。60 fps 取景时，控制更新的目标频率为 45 Hz，实际频率受画面、推理和蓝牙写入速度限制。

建议保持浮窗方向为「自动」。初次框选时等待位置确认，云台从小幅纠偏开始。靠近取景中心后允许少量偏差，减少静止目标的来回摆动。若持续提示位置偏差过大，请重新框选目标。屏幕旋转后也需重新框选。

选择「运动敏捷」和「灵敏」时，会对持续偏向同一侧的目标做细微纠偏。同时打开「动态节拍」和「4K 录像节能模式」，追踪在稳定时以 22 fps 为目标，运动或纠偏时最高 30 fps。相机本身的录像帧率不变。详细状态条中的 `Y≈` 表示结合手机姿态估算的偏航角，`Y` 表示云台直接上报的角度。

可选的「DJI Mimo（实验）」引擎从本机原版 Mimo 2.13.0 安装包导入。进入「跟随 → 参数微调 → 视觉追踪引擎 → DJI Mimo · 导入 APK」选择文件。无需安装 Mimo 或授予 root 权限。原有追踪引擎可独立使用。

**长焦跟随** 在系统相机 20:9 四档或五档倍率栏中，浮窗会自动识别镜头档位（兼容绿/红/黄高亮主题）。白色倍率表示自动，点击可切到黄色的手动补偿，长按恢复自动。此按钮只调整云台响应，不切换相机镜头。连续变焦、其他相机或录制时倍率栏隐藏的情况下，请检查显示值并按需手动匹配。快速转向、2× 录像预览推荐优先使用 Y+V。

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
