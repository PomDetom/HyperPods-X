# HyperPods-X 真机联调与测试记录

适配基线详见 [DEVICE-BASELINE.md](DEVICE-BASELINE.md)。本文档记录各功能迭代在目标真机（Xiaomi 17 Pro / HyperOS 4）及耳机（AirPods 5 / AirPods Pro 3）上的联调与验收结果。

---

## AACP 宿主迁移第十一阶段：退出 App 建连与整体验收（2026-11-30）

| 项目 | 详情 |
| --- | --- |
| 分支 | `dev/aacp-host-migration` |
| 构建号 | `versionCode=59` (`0.5.1-dev-device-test`, `deviceTest`) |
| 门禁 | `:core:protocol:test` (143/143)、`:core:wire:testDebugUnitTest` (19/19)、`:app:testDebugUnitTest` (111/111)、`:hook:compileDebugJavaWithJavac`、`:app:assembleDeviceTest` 通过 |

### 已实现与清理
- **协议与宿主精简 (`HubWire v9`)**：[HubWire](../core/wire/src/main/java/com/hyper/podsrx/hook/HubWire.java) 升级至 `VERSION = 9`，移除 `PUSH_CONTROL`、`PUSH_KEYS`、`SET_SPATIAL_FIXED`、`Keys` 载荷及 `Hello.controlTarget`；[NativeControlHost](../hook/src/main/java/com/hyper/podsrx/hook/NativeControlHost.java) 移除 `PendingIntent` 转发分支；[ConversationAudioHost](../hook/src/main/java/com/hyper/podsrx/hook/ConversationAudioHost.java) 与 [SpatialHost](../hook/src/main/java/com/hyper/podsrx/hook/SpatialHost.java) 退场跨进程 Binder 服务端与广播发现，保留进程内直接调用。
- **默认宿主托管与单所有权**：[HubHost](../hook/src/main/java/com/hyper/podsrx/hook/HubHost.java) 与 [DeviceRepository](../app/src/main/java/com/hyper/podsrx/device/DeviceRepository.kt) 默认开启 `"host_managed"`（`true`），移除 App 连接设置页中的「宿主管理 AACP（试验）」开关，保留「停止耳机服务」（`SET_HOST_MODE(false)`）以供按需停用与换绑清理；版本级回滚点固定为提交 `5363c01`。
- **退出 App 建连与后台组件**：删除 `ControlSession`、`ClassicTransport`、`EarDetectionController`、`ConversationBridge`、`NativeControlReceiver`、`BluetoothRouteGuard` 与 `SecureKeys`；[PodsService](../app/src/main/java/com/hyper/podsrx/device/PodsService.kt) 转为无后台状态的进程内门面对象；[AndroidManifest.xml](../app/src/main/AndroidManifest.xml) 移除 `<service PodsService>`、`BootReceiver`、`NativeControlReceiver` 及 `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_CONNECTED_DEVICE` / `RECEIVE_BOOT_COMPLETED` / `BLUETOOTH_SCAN` / `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` / `SPATIAL` 权限；[HyperPodsApp](../app/src/main/java/com/hyper/podsrx/HyperPodsApp.kt) 启动时自动清理废弃的 `connection` 通知渠道。

### 真机整体验收（Xiaomi 17 Pro `OS4.0.6.0.XBLCNXM` / AirPods 5 `A3441`）
1. **安装包组件与权限核查**：安装 `app-deviceTest.apk` 后 `dumpsys activity services com.hyper.podsrx` 返回空，`dumpsys package com.hyper.podsrx` 确认无已退场的服务、接收器与权限。
2. **默认宿主模式与 App 界面**：设置页已移除试验开关且状态栏无常驻连接通知，聆听模式、EQ、空间音频/头追与蓝牙重命名读写正常。
3. **强杀 App 后独立运行**：强行停止 App 后实测 `pidof com.hyper.podsrx` 为空，仅 `com.xiaomi.bluetooth`（UID `1002`）持有 L2CAP `port=4097` 会话；开盖弹窗、超级岛、融合设备中心、入耳检测、对话感知与头部追踪均独立工作。
4. **无 App 进程时冷重启蓝牙宿主**：保持 App 未启动状态下执行 `am force-stop com.xiaomi.bluetooth`（PID `18682` → `28993`），宿主在无 App 参与下自动完成 L2CAP `port=4097` 重建（`session=1`）、`A3441` 状态回读、入耳同步、连接通知投递与 ROM 原生 AACP 通道抑制。
5. **整机重启零启动使用**：重启手机并解锁且全程不打开 App，宿主（PID `7891`）于 `11:32:23` 自动完成 L2CAP `port=4097` 建连并正常响应开盖、超级岛与融合设备中心控制。
6. **停止与恢复托管**：App 内「停止耳机服务」正常释放宿主会话并清理界面状态，恢复连接后重新建连生效。

### 已知限制
- 本轮真机整体验收仅覆盖 AirPods 5（`A3441`），AirPods Pro 3（`A3065`）待设备就位后补测第 11 阶段回归验证。

---

## AACP 宿主迁移第十阶段：开盖重连、连接提示与锁屏通知兜底（2026-11-30）

| 项目 | 详情 |
| --- | --- |
| 分支 | `dev/aacp-host-migration` |
| 构建号 | `versionCode=59` (`deviceTest`, 更新时间 `2026-11-30 10:27:04`) |
| 门禁 | `:core:protocol:test` (143/143)、`:core:wire:testDebugUnitTest` (20/20)、`:app:testDebugUnitTest` (111/111)、`:hook:compileDebugJavaWithJavac`、`:app:assembleDeviceTest` 通过 |

### 已实现与验证
- **连接提示策略与宿主接线**：新增 [ConnectionNoticePolicy](../core/protocol/src/main/kotlin/com/hyper/podsrx/protocol/ConnectionNoticePolicy.kt) 封装 10 秒自动提示冷却、回读重连静默、耳机电量与 A2DP 双前提门控；[HostAacpSession](../hook/src/main/java/com/hyper/podsrx/hook/HostAacpSession.java) 实时同步 A2DP 状态与 `onAudioReadyChanged`，[HubHost](../hook/src/main/java/com/hyper/podsrx/hook/HubHost.java) 在宿主模式下直接驱动原生弹窗／超级岛／锁屏通知连接提示，并在 [PodsService](../app/src/main/java/com/hyper/podsrx/device/PodsService.kt) 侧做宿主模式互斥。
- **锁屏通知兜底**：新增 [HostPopupPresenter](../hook/src/main/java/com/hyper/podsrx/hook/HostPopupPresenter.java) 以 `com.xiaomi.bluetooth` 宿主渠道 `hyperpods_lid_notice`（`IMPORTANCE_HIGH`、`VISIBILITY_PUBLIC`）直接投递开盖与连接通知，利用宿主系统级锁屏白名单避免被 HyperOS `KeyguardCoordinator` 过滤；合盖自动撤回通知，投递前清理旧记录避免 `isUpdate=T` 折叠。
- **移除兼容电量卡片**：移除 `LidPresentation.COMPATIBILITY_CARD`、悬浮卡片 UI、`SettingsToggle.NATIVE_POPUP`（系统原生弹窗开关）、`overlayPermission`（悬浮显示权限）及 `SYSTEM_ALERT_WINDOW` 权限声明，统一仅使用 HyperOS 原生弹窗／超级岛与宿主通知兜底，并同步更新 [NATIVE-POPUP.md](NATIVE-POPUP.md) 与 [aacp-migration-inventory.md](roadmap/aacp-migration-inventory.md)。
- **真机验收（Xiaomi 17 Pro `OS4.0.6.0.XBLCNXM` / AirPods 5 `A3441`）**：
  - **锁屏开盖通知**：无 App 进程锁屏点亮开盖触发 `Posted host notice: AirPods · 充电盒已打开`（`11 ms` 内投递），锁屏可见、合盖自动撤回、点击可进入设置页。
  - **桌面开盖防重与回读静默**：桌面开盖弹出原生快连弹窗并拉起宿主 AACP 会话，10 秒内戴耳连上音频不重复提示；非桌面切换降噪触发回读重连全程静默，应用内开盖正常显示超级岛。
  - **纯连接提示**：脱离 10 秒开盖窗口手动重连后，桌面触发 `Host connection notice: native dialog`，应用内触发 `Host connection notice: native island`。
  - **BLE / 电量 / 超级岛回归**：熄屏后 `Hub live scan off`（`LE scans Started/Stopped: 1751 / 1751`），入盒充电盒超级岛（`Alert Docked`）与满电提醒（`Alert Full`）正常。

---

## AACP 宿主迁移第九阶段：动态头追、校准、回中与融合设备中心三档空间音频（2026-11-27）

| 项目 | 详情 |
| --- | --- |
| 分支 | `dev/aacp-host-migration` |
| 构建号 | `versionCode=59` (`deviceTest`, 更新时间 `2026-11-27 18:03:02`) |
| 门禁 | `:core:protocol:test` (135/135)、`:core:wire:testDebugUnitTest` (20/20)、`:app:testDebugUnitTest` (111/111)、`:hook:compileDebugJavaWithJavac`、`:app:assembleDeviceTest` 通过 |

### 已实现与验证
- **协议扩展 (`HubWire` v8)**：升级至 `VERSION = 8`，新增 `SPATIAL_ACTION = 13`，扩展 `HubBundles.Spatial` 状态字段并保持 `sameContent` 忽略 `packets`/`poses`/`rate` 高频计数，避免 50Hz 姿态流引发广播风暴。
- **宿主头追、校准与清理运行时**：新增 `HostHeadTracking` 并打通 `HostAacpSession`（并行消费 `0x17` RTBuddy 姿态帧与 `0x4b` 对话感知）及 `SpatialHost` 进程内虚拟 HID 路径（`startTrackingLocal`/`submitPoseLocal`/`stopTrackingLocal`）；支持通过 `SPATIAL_ACTION_SYNC_CALIBRATION` 自动迁移 App 存量校准矩阵至宿主持久化存储 `hyperpods_spatial_calibration`。
- **App 路由与状态投影**：`HubClient` 与 `PodsService` 将模式切换（关闭／固定／头部追踪）、三轴校准、取消校准及正视回中路由至宿主，试听保留在 App 内；`DeviceRepository` 将宿主状态与本地化提示（`SPATIAL_NOTICE_*`）同步投影至 UI。
- **融合设备中心三档空间音频与排版调整**：`NativeControlPanelAdapter`、`NativeSpatialControlAdapter`、`NativeControlHost` 与 `HubReader` 协同启用卡片原生三档空间音频选卡（**关闭 - 沉浸声 - 头部追踪**）并调整至噪声控制区块上方，保留三档视觉顺序及原有点击逻辑，真机联调与切换均通过。

---

## AACP 宿主迁移第八阶段：固定空间音频（2026-11-27）

| 项目 | 详情 |
| --- | --- |
| 分支 | `dev/aacp-host-migration` |
| 构建号 | `versionCode=59` (`deviceTest`, 更新时间 `2026-11-27 16:42:00`) |
| 门禁 | `:core:protocol:test` (135/135)、`:core:wire:testDebugUnitTest` (19/19)、`:app:testDebugUnitTest` (111/111)、`:hook:compileDebugJavaWithJavac`、`:app:assembleDeviceTest` 通过 |

### 已实现与验证
- **协议与状态镜像**：`HubWire` 升级至 `VERSION = 7`，新增 `SET_SPATIAL_FIXED = 12` 与 `HubBundles.Spatial` 快照，并在宿主接管期间同步映射至 `State.spatial` 及 `HubBundles.Control.spatial*`。
- **宿主空间音频控制**：`SpatialHost`、`SpatialRenderer`、`HubHost` 与 `NativeControlHost` 在蓝牙宿主内直接管理固定／关闭切换与系统 `Spatializer` / 输出设备偏好状态，脱离 App 进程即可响应原生面板切换。
- **真机问题修复与回归**：
  - 补充 `SpatialHost` 对 A2DP 连接与活动设备变更广播监听及 `SpatialOutputPreference.isBoundMediaOutput` 兜底，修复接入/切换后融合设备中心不显示空间音频按钮的问题。
  - 新增 `HubHost.publishImmediate()` 与 `NativeSpatialControlAdapter` 在途目标值 `pendingTarget`、`HubReader.pull()` 立即同步及非强制刷新，消除融合设备中心按钮 `0 -> 1 -> 0` 回弹抽搐。
- **真机验收通过**：融合设备中心空间音频按钮显示正常、切换流畅无回弹，App、融合设备中心及小米音效（Sound Settings）三方状态同步一致。

---

## AACP 宿主迁移第七阶段：对话感知（2026-11-27）

| 项目 | 详情 |
| --- | --- |
| 分支 | `dev/aacp-host-migration` |
| 构建号 | `versionCode=59` (`deviceTest`) |
| 门禁 | `:core:protocol:test` (135/135)、`:core:wire:testDebugUnitTest` (18/18)、`:app:testDebugUnitTest` (111/111)、`:hook:compileDebugJavaWithJavac`、`:app:assembleDeviceTest` 通过 |

### 已实现与验证
- **协议与状态镜像**：`HubWire` 升级至 `VERSION = 6`，新增 `HubBundles.Conversation`（`enabled` / `speaking` / `ducked` / `gain` / `restoreGain` / `stage`）及 `State.conversation`，覆盖 `HubBundlesTest.conversationSnapshotSurvivesTheTrip`。
- **宿主对话感知与压低策略**：新增 `HostConversation`，复用 `core/protocol` 的 `ConversationPolicy` 在 `com.android.bluetooth` 内处理说话检测（`onConversation`）与音源/路由切换（`onAudioSource`），通过 `ConversationAudioHost.dispatchLocal` 直接调用宿主机本地 `AudioManager` 执行平滑压低与恢复。
- **App 侧互斥与状态同步**：`ConversationController` 新增 `setSuspendedByHost`，宿主接管期间挂起 App 本地 AACP 对话压低监听与计时任务，由 `DeviceRepository` 直接投影 `HubBundles.Conversation` 至 UI。
- **真机安装**：已在测试设备 `290ff5f5` 上安装 `versionCode=59` 验证包。

### 已知限制
- **真机发声压低实测**：当前测试环境不便实测说话语音触发，说话触发压低、持续说话顺延，以及闭麦超时/摘耳/路由切出/来电/断连/LSPosed 重载后音量恢复待真机听音回归验证。

---

## AACP 宿主迁移第六阶段：自动入耳检测（2026-11-27）

按 [AACP 宿主迁移路线](roadmap/aacp-host-migration.md) 第六阶段在 `com.xiaomi.bluetooth` 宿主接管自动入耳检测，在 App 进程停止时执行摘耳暂停与戴回续播。

- **实现范围**：
  - [HubWire](../core/wire/src/main/java/com/hyper/podsrx/hook/HubWire.java) 升级至 `VERSION = 5` 并新增 `SET_EAR_AUTOMATION = 11`；[HubBundles](../core/wire/src/main/java/com/hyper/podsrx/hook/HubBundles.java) 扩展 `State.wearPrimary`、`State.wearSecondary`、`State.earDetectionStatus`、`EAR_STATUS_*` 与 `earAutomationRequest()`，补齐 [HubBundlesTest](../core/wire/src/test/java/com/hyper/podsrx/hook/HubBundlesTest.java) 单测。
  - 新增 [HostEarDetection](../hook/src/main/java/com/hyper/podsrx/hook/HostEarDetection.java) 复用 [EarPlaybackPolicy](../core/protocol/src/main/kotlin/com/hyper/podsrx/protocol/EarPlaybackPolicy.kt)，于主 Looper 串行处理佩戴报告、播放状态、通话模式与媒体输出路由校验，并派发 `MEDIA_PAUSE` / `MEDIA_PLAY` 媒体按键；[HostAacpSession](../hook/src/main/java/com/hyper/podsrx/hook/HostAacpSession.java) 与 [HubHost](../hook/src/main/java/com/hyper/podsrx/hook/HubHost.java) 恢复 `ear_automation` 偏好、响应 `SET_EAR_AUTOMATION` 同步，并在断连、切出宿主模式或解绑时清理暂停归属。
  - [HubClient](../app/src/main/java/com/hyper/podsrx/device/HubClient.kt)、[PodsService](../app/src/main/java/com/hyper/podsrx/device/PodsService.kt)、[EarDetectionController](../app/src/main/java/com/hyper/podsrx/device/EarDetectionController.kt) 与 [DeviceRepository](../app/src/main/java/com/hyper/podsrx/device/DeviceRepository.kt) 在宿主模式下挂起 App 侧入耳执行器并同步显示宿主佩戴与检测状态。
- **构建与单测门禁**：`core:protocol:test`（135 项）、`core:wire:testDebugUnitTest`（17 项）、`app:testDebugUnitTest`（111 项）、`:hook:compileDebugJavaWithJavac` 与 `:app:assembleDeviceTest` 全部通过。
- **真机验收（Xiaomi 17 Pro `OS4.0.6.0.XBLCNXM` / AirPods 5 `A3441`，脱敏地址 `XX:XX:XX:XX:3F:48`，固件 `90.3431000025000000.7362`，`com.xiaomi.bluetooth` PID `23886`）**：
  - **无 App 进程摘耳暂停与戴回续播**：`pidof com.hyper.podsrx` 为空时，媒体播放中摘耳上报 `Host ear wearing: primary=OUT_OF_EAR secondary=IN_EAR` 后 `3 ms` 内触发 `Host ear detection dispatched MEDIA_PAUSE`；重新戴回（`primary=IN_EAR secondary=IN_EAR`）后 `5 ms` 内触发 `Host ear detection dispatched MEDIA_PLAY`。
  - **手动暂停保护**：手动暂停后多次单耳摘戴与双耳戴回均正常记录 `Host ear wearing` 状态迁移，未误触发 `MEDIA_PLAY`。

---

## AACP 宿主迁移第五阶段：自适应强度、EQ 和其余耳机设置（2026-11-27）

按 [AACP 宿主迁移路线](roadmap/aacp-host-migration.md) 第五阶段实现自适应降噪强度（`0x2E`）、独立 EQ（`0x63`）与其余耳机设置写入及回读链路，并在切回自适应模式时保留用户上次强度调整。

- **实现范围**：
  - [ControlCommands](../core/protocol/src/main/kotlin/com/hyper/podsrx/protocol/ControlCommands.kt) 新增共享校验与多字节辅助方法 `isControlAllowed`、`valuesForWrite`、`callControlValues`；`onEqualizer` 返回 `Report`；`onControl` 在切出自适应模式时仅撤销未发出的待写目标，保留同会话已发送的 `adaptiveTarget` 供切回自适应复用，补齐 [ControlCommandsTest](../core/protocol/src/test/kotlin/com/hyper/podsrx/protocol/ControlCommandsTest.kt) 单测。
  - [HubWire](../core/wire/src/main/java/com/hyper/podsrx/hook/HubWire.java) 升级至 `VERSION = 4`；[HubBundles](../core/wire/src/main/java/com/hyper/podsrx/hook/HubBundles.java) 扩展 `State.pendingValues`、`State.adaptiveTarget` 与自适应拒绝原因常量，补齐 [HubBundlesTest](../core/wire/src/test/java/com/hyper/podsrx/hook/HubBundlesTest.java) 单测。
  - [HostAacpSession](../hook/src/main/java/com/hyper/podsrx/hook/HostAacpSession.java) 与 [HubHost](../hook/src/main/java/com/hyper/podsrx/hook/HubHost.java) 开放全部 14 项标准控制项、`0x24` 通话按压映射及 `0x63` EQ 写入与回读确认，并在回读重连期间保留既有控件与 EQ 快照。
  - [Controls](../app/src/main/java/com/hyper/podsrx/device/Controls.kt)、[PodsService](../app/src/main/java/com/hyper/podsrx/device/PodsService.kt)、[DeviceRepository](../app/src/main/java/com/hyper/podsrx/device/DeviceRepository.kt) 与 [DeviceUiState](../app/src/main/java/com/hyper/podsrx/ui/ios/DeviceUiState.kt) 在宿主模式下路由全部控制项、EQ 与通话按压设置，移除切入自适应时强制重置 `0x2E = 50` 的默认写入，并补齐 [ChimeControlTest](../app/src/test/java/com/hyper/podsrx/device/ChimeControlTest.kt) 与 [ListeningControlsTest](../app/src/test/java/com/hyper/podsrx/ui/ios/ListeningControlsTest.kt) 单测；同步更新 [AACP 完整迁移清单](roadmap/aacp-migration-inventory.md)。
- **构建与单测门禁**：`core:protocol:test`（135 项）、`core:wire:testDebugUnitTest`（16 项）、`app:testDebugUnitTest`（111 项）、`:hook:compileDebugJavaWithJavac` 与 `:app:assembleDeviceTest` 全部通过。
- **真机验收（Xiaomi 17 Pro `OS4.0.6.0.XBLCNXM` / AirPods 5 `A3441`，脱敏地址 `XX:XX:XX:XX:3F:48`，固件 `90.3431000025000000.7362`）**：
  - **自适应强度（`0x2E`）连续调节与保留**：连续拖动滑块发出 `Host AACP control write: id=0x2e values=[67] -> [88] -> [90]`；随后经 `降噪(2) -> 自适应(4) -> 通透(3) -> 自适应(4) -> 关闭(1) -> 自适应(4)` 及融合设备中心切至降噪，未再触发 `0x2e=50` 覆盖写入，切回自适应保留上次调整值。
  - **独立 EQ（`0x63`）写入与回读**：切换自定均衡器开关 `[1, 67, 91, 82]` 与 `[2, 67, 91, 82]`，经 `3 s` 回读重开通道后均确认 `Host AACP equalizer confirmed` -> `Host control confirmed: id=0x100`。
  - **其余控制项（以 `0x1B` 单耳降噪验证）**：写入 `[1, 0, 0, 0]` 与 `[2, 0, 0, 0]` 经回读通道确认 `Host AACP control confirmed: id=0x1b` -> `Host control confirmed: id=0x1b`，回读重连期间界面状态保持稳定。

---

## AACP 宿主迁移第四阶段：四档聆听模式与命令回读（2026-11-27）

按 [AACP 宿主迁移路线](roadmap/aacp-host-migration.md) 第四阶段实现四档聆听模式宿主唯一写入队列、写后回读与融合设备中心 HyperOS 4 适配。

- **实现范围**：
  - [ControlCommands](../core/protocol/src/main/kotlin/com/hyper/podsrx/protocol/ControlCommands.kt) 新增 `OFF_MODE_OPTION = 0x34`、`isOffModeAllowed()` 及 `0x34 == 2` 时对关闭档（`MODE = 1`）的拦截门控，补齐 [ControlCommandsTest](../core/protocol/src/test/kotlin/com/hyper/podsrx/protocol/ControlCommandsTest.kt) 单测。
  - [HubWire](../core/wire/src/main/java/com/hyper/podsrx/hook/HubWire.java) 升级至 `VERSION = 3` 并新增 `SUBMIT_CONTROL` 与 `ON_COMMAND_RESULT`；[HubBundles](../core/wire/src/main/java/com/hyper/podsrx/hook/HubBundles.java) 扩展 `CommandRequest`、`CommandResult`（含 `ACCEPTED/CONFIRMED/UNCHANGED/REJECTED/TIMEOUT/FAILED` 与失败原因码）及 `State.pending`，补齐 [HubBundlesTest](../core/wire/src/test/java/com/hyper/podsrx/hook/HubBundlesTest.java) 单测。
  - [HostAacpSession](../hook/src/main/java/com/hyper/podsrx/hook/HostAacpSession.java)、[HubHost](../hook/src/main/java/com/hyper/podsrx/hook/HubHost.java) 与 [NativeControlHost](../hook/src/main/java/com/hyper/podsrx/hook/NativeControlHost.java) 接入 `ControlCommands` 唯一宿主写入队列、写后 `3 s` 回读重开通道与 `12 s` 确认超时；App 停止时融合设备中心降噪请求直连宿主会话。
  - [HubClient](../app/src/main/java/com/hyper/podsrx/device/HubClient.kt)、[DeviceRepository](../app/src/main/java/com/hyper/podsrx/device/DeviceRepository.kt) 与 [PodsService](../app/src/main/java/com/hyper/podsrx/device/PodsService.kt) 在宿主模式下将 `0x0d` 四档聆听模式写入路由至 `HubWire.SUBMIT_CONTROL` 并消费 `ON_COMMAND_RESULT` 与 `State.pending` 回读状态。
  - [NativeControlPanelAdapter](../hook/src/main/java/com/hyper/podsrx/hook/NativeControlPanelAdapter.java) 适配 HyperOS 4 `com.miui.circulateplus.world.headset.r` 双整型字段反射（优先取 `b`）、`headset_adaptive_selector` 图标回退、3000 ms 乐观选中与失败/超时回滚、MIUIX 触感反馈，以及 `关闭 - 通透 - 自适应 - 降噪` 排列顺序。
- **构建与单测门禁**：`core:protocol:test`（132 项）、`core:wire:testDebugUnitTest`（15 项）、`app:testDebugUnitTest`（110 项）、`:hook:compileDebugJavaWithJavac` 与 `:app:assembleDeviceTest` 全部通过。
- **真机验收（Xiaomi 17 Pro `OS4.0.6.0.XBLCNXM` / AirPods 5 `A3441`，脱敏地址 `XX:XX:XX:XX:3F:48`，固件 `90.3431000025000000.7362`）**：
  - **融合设备中心四档直写与动效**：`com.milink.service:ui` 成功加载 `Native adaptive headset panel adapter ready` 并展示 `关闭 - 通透 - 自适应 - 降噪` 四档；点击即时跳转目标档位且动效与回读正常，日志确认四档均走 `Submitted native panel anc request to host: 4/3/1/2` -> `Host AACP control write` -> `Host AACP control confirmed`。
  - **App 与融合设备中心同步**：通过原生卡片进入设置页（`Opening module headset settings from native card`）在 App 内切换模式（`4`/`2`），日志确认 `Host control accepted` -> `Host AACP control write` -> `Host AACP control confirmed` -> `Host control confirmed`，双端状态一致。

---

## AACP 宿主迁移第三阶段：宿主会话与读取链路（2026-11-27）

按 [AACP 宿主迁移路线](roadmap/aacp-host-migration.md) 第三阶段实现宿主 AACP 会话与读取链路，在 `com.xiaomi.bluetooth` 独立恢复绑定、授权与 BR/EDR L2CAP `PSM 0x1001` 会话。

- **实现范围**：
  - [AacpSessionPolicy](../core/protocol/src/main/kotlin/com/hyper/podsrx/protocol/AacpSessionPolicy.kt) 统一封装配对/ACL/音频路由/竞争输出/通话门控、握手帧序列、静默看门狗与退避策略。
  - [HubWire](../core/wire/src/main/java/com/hyper/podsrx/hook/HubWire.java) 升级至 `VERSION = 2` 并新增 `SET_HOST_MODE`、`REQUEST_RECONNECT`；[HubBundles](../core/wire/src/main/java/com/hyper/podsrx/hook/HubBundles.java) 扩展 `HostMode` 及 `State.hostOwned`、`State.sessionGeneration`、`State.equalizer`。
  - [HostClassicTransport](../hook/src/main/java/com/hyper/podsrx/hook/HostClassicTransport.java)、[AirCoreGuard](../hook/src/main/java/com/hyper/podsrx/hook/AirCoreGuard.java)、[HostAacpSession](../hook/src/main/java/com/hyper/podsrx/hook/HostAacpSession.java) 与 [HubHost](../hook/src/main/java/com/hyper/podsrx/hook/HubHost.java) 实现宿主持有 L2CAP 建连、ROM `ConnectL2cap` 拦截与旧通道释放、全量读取分发及 `KeyVault` 持久化。
  - [DeviceRepository](../app/src/main/java/com/hyper/podsrx/device/DeviceRepository.kt)、[FrameworkBridge](../app/src/main/java/com/hyper/podsrx/device/FrameworkBridge.kt)、[ControlSession](../app/src/main/java/com/hyper/podsrx/device/ControlSession.kt)、[HubClient](../app/src/main/java/com/hyper/podsrx/device/HubClient.kt)、[PodsService](../app/src/main/java/com/hyper/podsrx/device/PodsService.kt) 及双风格设置页新增默认关闭的「宿主管理 AACP（试验）」开关与单所有者交接。
- **构建与单测门禁**：`core:protocol:test`（131 项）、`core:wire:testDebugUnitTest`（14 项）、`app:testDebugUnitTest`（110 项）、`:hook:compileDebugJavaWithJavac` 与 `:app:assembleDeviceTest` 全部通过。
- **真机验收（Xiaomi 17 Pro `OS4.0.6.0.XBLCNXM` / AirPods 5 `A3441`，脱敏地址 `XX:XX:XX:XX:3F:48`，固件 `90.3431000025000000.7362`）**：
  - **强杀 App 保活**：`am force-stop com.hyper.podsrx` 后 `pidof com.hyper.podsrx` 为空，宿主记录 `App left the hub` 但保持 L2CAP 会话与 `Host AACP audio source` 事件读取。
  - **无 App 蓝牙开关恢复**：无 App 状态下关闭并重开蓝牙，宿主（`app_uid: 1002`）自动释放旧通道并重建 `channel: 4097`（`rx_mtu: 8087`），融合设备中心恢复 `matched=true, live=true, connected=true` 并回读型号与固件。
  - **无 App 宿主冷重启恢复**：`am force-stop com.xiaomi.bluetooth` 后宿主自动重建（PID `4460 -> 14158`），在 `State hub ready` 后 `25 ms` 内恢复 `channel: 4097` 连接与 `A3441` 信息回读，并持续拦截 ROM `ConnectL2cap`。

---

## AACP 宿主迁移第二阶段：融合设备中心卡片与“更多设置”（2026-11-27）

按 [AACP 宿主迁移路线](roadmap/aacp-host-migration.md) 第二阶段完成融合设备中心展示身份、“更多设置”冷启动与 AACP 实时控制门控的解耦。

- **实现范围**：
  - [DeviceRepository](../app/src/main/java/com/hyper/podsrx/device/DeviceRepository.kt)、[FrameworkBridge](../app/src/main/java/com/hyper/podsrx/device/FrameworkBridge.kt)、[HubBundles](../core/wire/src/main/java/com/hyper/podsrx/hook/HubBundles.java)、[HubHost](../hook/src/main/java/com/hyper/podsrx/hook/HubHost.java) 与 [HubReader](../hook/src/main/java/com/hyper/podsrx/hook/HubReader.java) 持久化并保留已确认型号（`panel_model` / `State.model`），在 App 停止或宿主重启后继续有效。
  - [NativeControlWire](../core/wire/src/main/java/com/hyper/podsrx/hook/NativeControlWire.java) 新增 `isCardTarget` 与 `isSettingsTarget`，[NativeControlHost](../hook/src/main/java/com/hyper/podsrx/hook/NativeControlHost.java) 与 [NativeControlPanelAdapter](../hook/src/main/java/com/hyper/podsrx/hook/NativeControlPanelAdapter.java) 在系统音频活跃时维持型号渲染图与 Hub 电量展示，实时降噪/空间音频控制仍由 `livePresentation` 与回读状态门控；[NativeSettingsAdapter](../hook/src/main/java/com/hyper/podsrx/hook/NativeSettingsAdapter.java) 与 [MainActivity](../app/src/main/java/com/hyper/podsrx/MainActivity.kt) 移除心跳与连接态门控并忽略地址大小写差异。
- **构建与单测门禁**：`core:protocol:test`（126 项）、`core:wire:testDebugUnitTest`（13 项）、`app:testDebugUnitTest`（110 项）、`:hook:compileDebugJavaWithJavac` 与 `:app:assembleDeviceTest` 全部通过。
- **真机验收（Xiaomi 17 Pro `OS4.0.6.0.XBLCNXM` / AirPods 5 `A3441`）**：通过。AACP 未就绪时融合设备中心正常展示已确认型号渲染图与 Hub 电量，实时控制按钮保持会话可用性判定，点击“更多设置”可直接冷启动 `DeviceSettingsActivity`。

---

## AACP 宿主迁移第一阶段：真机基线与会话选型（2026-11-27）

按 [AACP 宿主迁移路线](roadmap/aacp-host-migration.md) 第一阶段要求完成宿主环境检查、`BluetoothExtension.apk` 静态分析、AirPods 5 实机建连基线采集，并确认采用 **方案 B（Hub 自建 BR/EDR L2CAP `PSM 0x1001` 会话）**。

### 1. 实测环境与宿主权限

| 项目 | 实测值 |
| --- | --- |
| 测试设备 | Xiaomi 17 Pro（`25098PN5AC` / `pandora`），系统指纹 `Xiaomi/pandora/pandora:17/CP2A.260605.016/OS4.0.6.0.XBLCNXM:user/release-keys` |
| 宿主包与进程 | `com.xiaomi.bluetooth`（`/system_ext/app/BluetoothExtension/BluetoothExtension.apk`，PID `32733`） |
| 宿主 UID 与权限 | `sharedUser=android.uid.bluetooth`（UID `1002`）；`BLUETOOTH_CONNECT`、`BLUETOOTH_SCAN`、`BLUETOOTH_PRIVILEGED`、`BLUETOOTH_STACK`、`BLUETOOTH_ADMIN` 均为 `SYSTEM_FIXED \| GRANTED_BY_DEFAULT` |
| 被测应用版本 | `com.hyper.podsrx` `0.5.1-dev-device-test`（`versionCode=59`） |
| 被测耳机 | AirPods 5 `A3441`（脱敏地址 `XX:XX:XX:XX:3F:48`，固件 `90.3431000025000000.7362`，A2DP / HFP 活跃连接） |

### 2. `AirCoreManager` 静态与实机行为

对 `/system_ext/app/BluetoothExtension/BluetoothExtension.apk`（`classes.dex`）反汇编及真机 `logcat` 跟踪结果：

- **建连路径**：`AirCoreManager`（`La2/a;`）在 `handleHfpConnectionChanged` 与 `handleHfpServiceConnected` 后向内部 Handler 投递延迟消息 `what=1`（2 s），在 `La2/a;.i` 中调用 `AirLocalStorage.isFeatureSupport(context, device, "ConnectL2cap")`。通过后由 `La2/b;.b` 将设备写入 `persist.bluetooth.l2cap.connect.fcr.basic.mode.whitelist`，由 `La2/f;.g` 反射调用 `BluetoothDevice.createL2capSocket(4097)`。
- **AirPods 5 实测表现**：HFP 连接后 2 s 触发 `AirCoreManager: msg.what: 1`，随后 `AirLocalStorage: isFeatureSupport deviceModel is null` -> `onDeviceConnected not target devices`，未建立 ROM 原生通道。
- **断线与释放**：`ReceiveDataThread`（`Lc2/g;`）读异常后由 `La2/b;.g` 从上述白名单移除设备并经 `Lc2/f;.f` -> `Lc2/e;.e()` 关闭 `BluetoothSocket`，无独立于 HFP 事件的自动重连循环；通过 `BluetoothHeadsetService` 持有的 `AirCoreManager` 断连入口可关闭旧套接字并清理 `WearDetectionManager`（`Ld2/a;`）。
- **协议能力上限（否定方案 A 依据）**：
  - `Lc2/a;` 仅发送 AACP 1.2 握手（`00 00 04 00 01 00 02 00 ...`）、`0x0F` 通知订阅与硬编码 `0x34=01`，未发送 `0x4D` 能力声明与 `0x30/0x31` 身份密钥请求。
  - `Lf2/b;` 仅支持写入 `air_anc`（`0x0D`）；`Lf2/c;` 仅解析 `0x0D`、`0x1B`、`0x0A`、`0x06`、`0x04` 五类字段，不支持 `0x2E` 自适应强度、`0x63` EQ、`0x4B` 对话感知与 `0x17` 姿态流。
  - 建连同时拉起原生 `WearDetectionManager`，与模块 `EarPlaybackPolicy` 存在媒体按键冲突风险。

### 3. AirPods 5（`A3441`）应用基线与扫描/接收器状态

- **锁屏保护**：锁屏息屏状态（`mWakefulness=Dozing`、`mDreamingLockscreen=true`）启动应用（PID `703`，`PodsService` 前台运行）完成 `App joined the hub`，受 `ControlSession.phoneInUse()` 保护未发起 L2CAP 建连。
- **解锁建连与回读**：解锁后系统蓝牙栈（`btif_sock_l2cap.cc`）为 `xx:xx:xx:xx:3f:48` 建立经典 L2CAP 通道（`channel: 4097`、`is_le: false`、`rx_mtu: 8087`、`app_uid: 10424`）；`ControlSession` 完成握手并回读 `A3441` 状态，包括 `0x0d`（`[2, 0, 0, 0]`）、`0x25`（`[1, 0, 0, 0]`）、`0x23`（`[0, 0, 0, 0]`）、`0x1f`（`[80, 80, 0, 0]`）、`0x2e`（`[50, 0, 0, 0]`）、`0x4e` 卡片状态、`0x0e` 音频来源（`2` -> `0`）、`0x06` 佩戴状态（`OUT_OF_EAR / OUT_OF_EAR`）及 `0x31` 身份密钥，并确认融合设备中心 `Native fusion target: matched=true`（`model=A3441`、`connected=true`、`heartbeatFresh=true`）。另记录到未解码报文 `0x55`（10 字节）、`0x2e`（17 字节）、`0x8`（10 字节）、`0xc`（14 字节）。
- **强杀清理与扫描/电量基线**：`am force-stop com.hyper.podsrx` 后宿主立即输出 `App left the hub` 并将 `connected` 置为 `false`；`dumpsys bluetooth_manager` 的 `LE Scanner Map` 显示 `android.uid.bluetooth:1002` 仅保留 Hub 的 2 个 BLE 扫描器（`LOW_LATENCY` 过滤 `[7, 25]` 与 `BALANCED` 过滤 `[7, 17]`）及 1 个系统 UUID 扫描器，功耗严重度均为 `NORMAL`；`dumpsys activity broadcasts` 中 `com.hyper.podsrx.HUB_CONNECT` 与 `com.hyper.podsrx.HUB_CAPABILITIES` 接收器各保持 1 个。亮息屏切换时 `Hub live scan off` / `Hub live scan live` 正常暂停与恢复，控制通道断开且无新广播满 60 s 后触发 `Hub hid readings unheard for 60 s` 淘汰过期电量读数。

### 4. 已确认方案与已知限制

- **会话所有权与回滚边界**（见 [AACP 会话所有权 Note](../.agents/notes/implemented/architecture/2026-11-26-aacp-session-ownership.md)）：确认由 `com.xiaomi.bluetooth` 内 Hub 自建 `PSM 0x1001` 会话；绑定设备处于宿主托管或 App 存活时统一拦截 `AirLocalStorage.isFeatureSupport(..., "ConnectL2cap")`，接管前先释放已有 `AirCoreManager` 套接字；试验阶段宿主开关默认关闭，保留 App 侧旧会话作为第 11 阶段退场前的回滚基线。
- **已知限制与待补测项**：
  - AirPods Pro 3（`A3065`）的 ROM 原生建连竞争、逐项能力清单实测在对应耳机就位后补测。
  - Hub 宿主侧直接调用 `createL2capSocket(0x1001)` 的建连与握手验证归入第 3 阶段实施与实测。
  - 熄屏静置 30 分钟扫描功耗及完整离开/返回场景待按长稳测试窗口补录。

---

## 0.5.0 架构重构与状态中心验收（2026-10-29）

完成将扫描与状态中枢迁入小米蓝牙宿主（`com.xiaomi.bluetooth`）状态中心（Hub）的重构验证：

### 1. 宿主状态中心机制与生命周期
- **熄屏扫描策略**：当时的目标 ROM 会挂起普通应用的熄屏 BLE 扫描。Hub 在亮屏时运行过滤扫描，在熄屏时暂停扫描，亮屏后恢复。 [迁移验证](https://github.com/YeFeng233/HyperPods-X/pull/2)
- **持久化与灾难恢复**：强杀小米蓝牙宿主后，Hub 可在 0.5 秒内自动重建，并由持久化 Keystore 密钥恢复广播解密；杀掉安全中心进程后，负一屏小组件仍能正常获取 Hub 聚合电量。
- **AACP 会话抢占防护**：当 HyperPods-X 应用存活时，Hub 自动协同系统蓝牙通道，避免系统原生通道抢占耳机设置的回报流。

### 2. 自动化测试与门禁验证
- **测试覆盖**：协议模块 101 项、通信模块 9 项、应用层 98 项，共计 **208 项单元测试全部通过（0 失败、0 错误）**；
- **静态检查**：Android Lint 0 错误；
- **构建规范**：R8 代码混淆优化完成，通过 APK v2 签名与 16 KB 页面对齐校验。

---

## 0.4.10 开盖自动回连与稳定性修复（2026-10-28）

- **开盖音频回连**：修复此前原生提示组件拦截 `CachedBluetoothDevice.connect(true)` 导致 A2DP/HFP 音频 profile 未及时拉起的问题；恢复系统原生回连逻辑，实现开盖即自动连接音频。
- **开盖布局防重叠**：解决耳机出盒时系统控制器重复绘制“正在连接”导致与模块电量卡片重叠的异常，跳过冗余的原生连接过渡层。
- **控制通道看门狗**：针对偶现的“L2CAP 通道建立后握手无回包”问题，加入 5 秒看门狗重试机制，超时自动断开并指数退避重建，最快 0.6 秒内恢复通信。

---

## 0.4.9 双界面支持与融合设备中心（2026-10-28）

- **双界面自由切换**：成功接入基于 Glasmio 的 iOS 拟态界面（`ui/ios/`），在“更多设置”中支持 miuix 与 iOS 实时无缝切换，持久化保存并在重启后恢复；SF Pro 字体渲染正常。
- **融合设备中心卡片**：
  - 勾选 `com.milink.service` 作用域后，系统控制中心的耳机卡片完整接入已绑定 AirPods；
  - 替换系统默认单调图标为对应型号的高清耳机渲染图；
  - 四档聆听模式（关闭/通透/自适应/降噪）按键与系统空间音频开关操控顺畅，状态回读平稳更新。
- **模块热重载与进程管理**：支持 libxposed API 102 热重载，覆盖安装时自动清理旧代监听并热替换；支持从 App“更多设置”一键授权 Root 优雅重启系统设置、小米蓝牙与设备互联宿主。

---

## 0.4.8 系统蓝牙列表入口直达（2026-10-28）

- **入口无缝挂接**：在系统设置的蓝牙设备列表中，接管已绑定 AirPods 卡片右侧的详情箭头（`preference_detail`），点击直接打开 HyperPods-X 设置；
- **隔离与安全性**：未绑定的 AirPods 或其他品牌蓝牙设备不受任何影响，继续执行系统原有逻辑；系统蓝牙详情页内的“HyperPods-X 高级设置”入口继续保留。

---

## 0.4.6 - 0.4.7 超级岛优化与连续自适应滑条（2026-10-28）

- **超级岛单耳分离展现**：针对超级岛组件裁切出独立的左右单耳高清素材，左侧显示左耳图标及电量，右侧显示右耳电量及图标，彻底去除多余留白；
- **自适应降噪连续调节**：接入连续滑杆算法，自适应降噪幅度支持 0～100 整数连续调节，支持滑动动态提交与串行防抖队列。

---

## 0.4.3 - 0.4.5 空间音频三档与对话感知（2026-10-26）

- **空间音频三档联动**：
  - 首页与二级页统一提供“关闭 / 固定 / 头部追踪”三档选择；
  - 头部追踪成功接入 `devmotion6` 动态姿态流，SensorService 生成系统级 `android.sensor.head_tracker` 节点，声场跟随头部转动实时渲染。
- **对话感知音轨调优**：
  - 监听耳机 `0x4B` 对话触发事件，在小米蓝牙宿主内通过 `VolumeShaper` 对当前输出到耳机的媒体音轨应用平滑音量包络（淡入 200ms，淡出 300ms）；
  - 避开系统全局音频焦点的暴力打断，完美兼容 HyperOS 的多应用同时发声设置。

---

## 0.4.1 - 0.4.2 智能入耳检测与提示音控制（2026-10-22）

- **入耳状态机**：
  - 支持摘下单耳暂停媒体、重新入耳继续播放；
  - 严格限制“仅自动恢复由本应用触发的暂停”，用户手动暂停的内容绝不误播放。
- **提示音量下限适配**：
  - 实测验证 AirPods 5 固件对提示音量的有效取值区间为 **15 ～ 100**，修正了早期界面允许设置低于 15 导致耳机固件静默拒绝的问题。

---

## 基础功能与硬件控制回读一览

各功能在目标耳机（AirPods 5 / AirPods Pro 3）上的控制与状态回读验证情况：

| 功能模块 | 控制通道 / 指令 | 验证状态 | 说明 |
| --- | --- | --- | --- |
| **聆听模式** | AACP `0x0d`（关闭/降噪/通透/自适应） | 通过 | 支持双向状态回读与界面即时高亮 |
| **自适应强度** | AACP `0x2e`（0～100 连续幅度） | 通过 | 支持滑块微调与串行提交防抖 |
| **手势与触控** | AACP `0x17`（连按速度）、`0x18`（长按时长） | 通过 | 配置双向写入与回读确认正常 |
| **滑动调音** | AACP `0x25`（开关）、`0x23`（时长） | 通过 | 耳机柄部滑动调音正常工作 |
| **提示音量** | AACP `0x1f`（区间 15～100） | 通过 | 固件边界校正完成，调音生效 |
| **入耳检测** | 传感器状态机 + 媒体控制链路 | 通过 | 摘下暂停、戴回续播，不打扰手动暂停 |
| **空间音频** | 动态 RTBuddy service 15 + 系统 Spatializer | 通过 | 50 Hz 真实姿态流、三轴校准与动态头追顺畅 |
| **开盖弹窗** | 宿主 Provider 拦截 + 快连组件复用 | 通过 | 毫秒级极速响应，左右耳及盒体电量精确展示 |
| **超级岛** | `StatusBarManager.setStatus` + 单耳独立切片 | 通过 | 左右耳独立百分比电量清晰呈现 |
