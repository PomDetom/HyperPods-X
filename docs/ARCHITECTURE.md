# HyperPods-X 当前架构

HyperPods-X 通过 LSPosed 接入 HyperOS 的蓝牙扩展和系统界面。Android 蓝牙栈负责配对与传输，`com.xiaomi.bluetooth` 进程内的模块 Hub 独占已绑定 AirPods 的 AACP 控制会话与常驻运行逻辑；HyperPods-X App 仅保留界面配置、显式预览、校准向导与试听入口，不持有 AACP 套接字，也不运行后台前台服务。迁移路线与各阶段验收见 [AACP 宿主迁移路线](roadmap/aacp-host-migration.md)。

## 运行拓扑

```mermaid
flowchart TB
    AIR["AirPods 与充电盒"]
    BT["Android 系统蓝牙栈<br/>com.android.bluetooth"]
    APP["HyperPods-X App<br/>界面、校准向导、显式预览、HubClient"]
    subgraph MI["小米蓝牙扩展主进程 · com.xiaomi.bluetooth (UID 1002)"]
        ROM["小米原生 AirCoreManager"]
        HUB["模块 HubHost · 状态中枢与策略调度"]
        SESSION["HostAacpSession · L2CAP PSM 0x1001 独占会话"]
        RUNTIME["宿主常驻引擎 · 入耳联动、对话降音、空间音频与头追、开盖/连接提示"]
        GUARD["AirCoreGuard · 抑制并释放 ROM 原生 AACP 通道"]
        HUB <-->|状态汇总与命令队列| SESSION
        SESSION <-->|佩戴/对话/姿态流| RUNTIME
        HUB -.->|绑定且宿主托管时拦截 ConnectL2cap| ROM
        GUARD -.->|接管前断开既有通道| ROM
    end
    FUSION["设备互联 · 融合设备中心"]
    SYSTEM["原生弹窗、超级岛、系统设置、电量小组件与锁屏通知"]

    AIR <-->|蓝牙音频、BLE、AACP| BT
    BT <-->|经典 L2CAP PSM 0x1001| SESSION
    BT <-->|BLE 扫描与广播| HUB
    APP <-->|HubWire v9 Binder 状态订阅与设置请求| HUB
    HUB <-->|状态查询与控制请求| FUSION
    HUB -->|电量、展示调度与系统通知| SYSTEM
```

| 组件 | 当前职责 |
| --- | --- |
| Android 蓝牙栈 | 实现配对、A2DP 媒体与 HFP 通话链路，提供 BLE 扫描和经典 L2CAP 传输。 |
| `HubHost` | 运行于小米蓝牙主进程，维护绑定设备、密钥保存（`KeyVault`）、BLE 广播融合、开盖/连接提示裁决与共享状态快照，通过 `HubWire v9` Binder 与 App 交互，并向系统消费者提供状态查询。 |
| `HostAacpSession` | 在宿主内独占建立并维护 BR/EDR L2CAP `PSM 0x1001` 会话，统一承担 AACP 握手、能力声明 `0x4D`、通知订阅 `0x0F`、身份材料 `0x30/0x31` 请求、串行命令队列与世代匹配回读。 |
| `AirCoreGuard` | 在目标型号支持原生 AACP 时，于绑定设备且处于宿主托管（`host_managed=true`）期间拦截 `ConnectL2cap` 能力检查；宿主接管或冷启动前先释放 `AirCoreManager` 既有通道与 `WearDetectionManager`。 |
| 宿主常驻引擎 | `HostEarDetection`、`HostConversation` + `ConversationAudioHost`、`HostHeadTracking` + `SpatialHost` 与 `HostPopupPresenter` 在小米蓝牙进程内直接消费耳机事件并执行媒体续播、`VolumeShaper` 降音、50 Hz 虚拟 HID 头追与锁屏通知兜底。 |
| `PodsService` & `HubClient` | App 侧进程内门面与 Binder 客户端（无 Android `Service` 与 `FOREGROUND_SERVICE`），向 `HubHost` 提交耳机设置、EQ、空间校准、本机蓝牙别名写入与显式预览请求。 |
| 系统界面集成 | 设备互联（`com.milink.service`）经 `NativeControlHost` 读取状态并直接提交降噪与三档空间音频；小米蓝牙 `:ui` 与 SystemUI 渲染原生弹窗与超级岛；系统设置与安全中心接入设备入口与电量小组件。 |

## 会话与故障边界

- **跨设备切换**：宿主从已绑定耳机的 A2DP 配置文件查询冷启动状态，后续跟踪该设备的连接广播。首次连接、重试、开盖唤醒和设置回读均要求 A2DP 已连接，并沿用通话与其他蓝牙输出保护。单独的 ACL、空闲 HFP 和 BLE 广播均不能触发 AACP 建连。暂停播放和锁屏不影响已建立的会话。
- **重连时序**：AACP 通道结束后，宿主丢弃旧会话积累的唤醒请求，至少等待 500 毫秒再尝试建连。设置回读也遵守该期限。每次发起建连前，分别查询绑定设备的经典蓝牙链路（BR/EDR）和 A2DP 状态，任一断开或查询失败均推迟建连。
- **音频断开**：A2DP 与通话音频（SCO）均断开后，宿主等待 2 秒。期间任一链路恢复即保留原会话，否则释放控制通道并清理回读状态。仅有 SCO 时保留已有会话，等待 A2DP 恢复且通话结束后才允许新建。经典 ACL 断开或蓝牙关闭时立即释放。详见[跨设备切换决策](../.agents/notes/implemented/bug-fix/2026-12-14-aacp-media-handoff.md)。
- **单会话所有权**：BR/EDR L2CAP `PSM 0x1001` 由 `com.xiaomi.bluetooth` 内 `HostAacpSession` 独占，开机解锁或宿主冷重启后无需启动 App 即可完成建连与常驻驱动。App 进程强杀或退出仅断开 `HubClient` Binder 订阅，不影响耳机控制、入耳检测、对话感知、头部追踪、融合设备中心与展示路径。
- **对话降音**：宿主收到耳机 `0x4B` 开始事件后检查佩戴、通话和媒体路由。降音期间每 250 毫秒复查条件，启动或保活成功后独立安排 500 毫秒后的下一次保活。重复事件和状态检查均不推迟保活。音轨执行器超过 1.5 秒未收到保活或单次降音达到 60 秒时恢复增益。排查步骤见[对话感知漏触发](LOGS.md#对话感知漏触发)。
- **命令与状态一致性**：App 设置页与融合设备中心共享宿主串行命令队列与会话世代号（`sessionGeneration`），区分请求受理、在途确认（`pending`）与耳机实机回读，断连或换绑时自动清理过期在途状态。
- **暂停与停止托管**：用户在 App 中触发「停止耳机服务」通过 `SET_HOST_MODE(false)` 立即清理挂起状态、重置佩戴归属与对话/头追状态并释放宿主 L2CAP 会话；重新启用或换绑时重新接管。
- **版本回滚基线**：第 11 阶段已移除 App 侧 `ControlSession` 与后台前台服务；若需回退到“App 持有 AACP 会话”的旧拓扑，可通过版本回滚切至基线提交 `5363c01`（第十阶段）。

## 源码职责

- `app/` 维护 miuix / iOS 双风格界面、设置入口、校准向导、显式预览与 `HubClient`。
- `core/protocol/` 维护无 Android 依赖的纯 Kotlin AACP 编解码、入耳策略、连接提示策略、姿态解算与单元测试。
- `core/wire/` 维护 `HubWire v9`、`HubBundles`、状态快照常量与 Parcelable/Bundle 单元测试。
- `hook/` 维护 LSPosed 注入、宿主 AACP 会话、ROM 通道守护、音频/空间/弹窗运行时及系统界面桥接。
