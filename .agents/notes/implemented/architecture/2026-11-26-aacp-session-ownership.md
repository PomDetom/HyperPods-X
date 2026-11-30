# Agent Note: AACP 会话所有权

Status: implemented

## Problem

早先由 App 持有 BR/EDR L2CAP `PSM 0x1001` 套接字，受制于 Android 后台限制与前台服务保活约束；同时小米原生 `AirCoreManager` 在支持的型号上会在 HFP 连接后延迟建连，目标机曾观察到耳机设置回报流转向最后建立的通道。既有 `ConnectL2cap` 拦截依赖 App 注册回调，宿主重启或 App 未启动时无法独占会话。长期运行于系统侧的功能需要由唯一且持久化存活的所有者持有控制通道。[真机竞争记录](https://github.com/YeFeng233/HyperPods-X/pull/2)

## Decision

采用 **由 `com.xiaomi.bluetooth` 中的 `HubHost` + `HostAacpSession` 自建并独占 BR/EDR L2CAP `PSM 0x1001` 会话**，并在第 11 阶段正式退场 App 侧 AACP 会话与后台前台服务：

- **宿主自建独占实现**：[HostAacpSession](../../../../hook/src/main/java/com/hyper/podsrx/hook/HostAacpSession.java) 与 [HostClassicTransport](../../../../hook/src/main/java/com/hyper/podsrx/hook/HostClassicTransport.java) 在 UID `1002`（`com.xiaomi.bluetooth`）内直接通过蓝牙栈接口建立与重建 L2CAP `PSM 0x1001` 会话，统一承担 AACP 握手、能力声明 `0x4D`、通知订阅 `0x0F`、身份材料 `0x30/0x31` 请求与 `KeyVault` 持久化，以及串行命令队列与世代匹配回读；[HubHost](../../../../hook/src/main/java/com/hyper/podsrx/hook/HubHost.java) 默认开启 `"host_managed"`（`true`）。
- **ROM 抑制与通道交接**：[AirCoreGuard](../../../../hook/src/main/java/com/hyper/podsrx/hook/AirCoreGuard.java) 在已绑定设备且处于宿主托管期间拦截 `AirLocalStorage.isFeatureSupport(..., "ConnectL2cap")`；宿主冷启动或热重载前若 `AirCoreManager` 已建连，先断开原生套接字并清理原生 `WearDetectionManager`，确认释放后再由宿主发起连接。
- **App 与跨进程边界收口**：`HubWire` 升级至 `v9`，移除 App 侧 `ControlSession`、`PodsService` Android `Service`、`BootReceiver`、`NativeControlReceiver` 及仅用于 App 持管路径的 `PUSH_CONTROL`/`PUSH_KEYS`/`SET_SPATIAL_FIXED` 事务和跨进程音频/空间 Binder 服务；App 通过进程内门面 [PodsService](../../../../app/src/main/java/com/hyper/podsrx/device/PodsService.kt) 与 [HubClient](../../../../app/src/main/java/com/hyper/podsrx/device/HubClient.kt) 订阅宿主快照、提交耳机控制及显式预览，并通过 `SET_HOST_MODE(false)` 支持暂停宿主托管。

详见 [当前架构](../../../../docs/ARCHITECTURE.md)、[AACP 宿主迁移路线](../../../../docs/roadmap/aacp-host-migration.md) 与 [真机测试记录](../../../../docs/TEST-REPORT.md)。

## Alternatives considered

- **维持 App 持有 AACP 会话。** 需长期保活前台服务与通知渠道，且锁屏/后台杀进程后失去连接；该架构已作为版本级回滚基线保留在提交 `5363c01`（第十阶段）。
- **复用 ROM 原生 `AirCoreManager` 会话（已否定）。** 对真机 `/system_ext/app/BluetoothExtension/BluetoothExtension.apk` 静态解析与 AirPods 5（`A3441`）实测确认，`AirCoreManager`（`La2/a;`）仅发送 AACP 1.2 握手与硬编码 `0x34=01`，缺少 `0x4D` 与 `0x30/0x31`，写入仅覆盖 `0x0D`、回读仅覆盖五类基础字段，缺失 `0x2E`/`0x63`/`0x4B`/`0x17`，且在 `A3441` 上因 `deviceModel is null` 未建连并存在 `WearDetectionManager` 媒体键冲突；若后续 HyperOS 版本原生完整开放 AACP 1.3 与全部扩展能力再重新评估。

## Consequences

- **优势与已验收能力**：开机解锁后无需启动 App 即可建立并保持唯一 AACP 会话，强杀 App、冷重启 `com.xiaomi.bluetooth` 后均可独立恢复；App 退出前台服务、`connection` 通知渠道与多余扫描/定位权限；系统面板、入耳联动、对话感知、头部追踪、开盖弹窗与锁屏通知共用统一会话所有权与状态快照。
- **代价与限制**：
  - 核心运行态耦合 `com.xiaomi.bluetooth` 内部类结构与 `createL2capSocket(4097)` 权限，HyperOS 大版本更新后若 `AirCoreManager`/`AirLocalStorage` 签名变化需同步适配 `AirCoreGuard`。
  - 第 11 阶段收尾已在 Xiaomi 17 Pro（`OS4.0.6.0.XBLCNXM`）与 AirPods 5（`A3441`）完成全量真机验收；AirPods Pro 3（`A3065`）尚未执行第 11 阶段实机复核，设备就位后需按[迁移范围](../../../../docs/roadmap/aacp-host-migration.md#迁移范围)补测并复审。
  - 若需临时停用可直接在 App 执行「停止耳机服务」（`SET_HOST_MODE(false)`）；若需整体回退至 App 自建会话架构，需回退至基线提交 `5363c01`。
