# HyperPods-X 当前架构

HyperPods-X 通过 LSPosed 接入 HyperOS 的蓝牙扩展和系统界面。Android 蓝牙栈负责配对和传输，HyperPods-X App 持有模块的 AACP 控制会话，小米蓝牙扩展中的 Hub 负责广播状态与系统展示。目标运行方式见 [AACP 宿主迁移路线](roadmap/aacp-host-migration.md)。

## 运行拓扑

```mermaid
flowchart TB
    AIR["AirPods 与充电盒"]
    BT["Android 系统蓝牙栈<br/>com.android.bluetooth"]
    APP["HyperPods-X App<br/>界面、PodsService、AACP 会话"]
    subgraph MI["小米蓝牙扩展主进程 · com.xiaomi.bluetooth"]
        ROM["小米原生 AirCoreManager"]
        HUB["模块 Hub · 扫描、电量、开盖、系统桥接"]
        FX["模块音频桥 · 音轨降音、Spatializer / 头追"]
        HUB -.->|已绑定且 App 已注册时拦截 ConnectL2cap| ROM
    end
    FUSION["设备互联 · 融合设备中心"]
    SYSTEM["原生弹窗、SystemUI、系统设置、电量小组件"]

    AIR <-->|蓝牙音频、BLE、AACP| BT
    BT <-->|经典 L2CAP PSM 0x1001| APP
    BT <-->|BLE 扫描与广播| HUB
    BT <-->|支持型号的原生 AACP| ROM
    APP <-->|Binder 状态与密钥、面板命令回传| HUB
    APP -->|降音请求与头部姿态| FX
    HUB <-->|状态查询与控制请求| FUSION
    HUB -->|电量、展示调度与系统广播| SYSTEM
```

| 组件 | 当前职责 |
| --- | --- |
| Android 蓝牙栈 | 实现配对、A2DP 媒体与 HFP 通话链路，提供 BLE 扫描和经典 L2CAP 传输。 |
| `PodsService` | 运行 `ControlSession`、入耳联动、对话事件处理和姿态计算。设置页恢复时可启动此服务。界面退到后台后，服务和会话仍可运行。 |
| `HubHost` | 在小米蓝牙进程扫描、核验和解密绑定耳机的广播，合并电量与充电状态，调度开盖展示和电量提醒。通过 Binder 接收 App 的控制快照与密钥，并提供只读状态给系统界面。 |
| `AirCoreManager` | HyperOS 自带的 AirPods 控制路径。项目在支持型号上观察到 ROM 在 HFP 连接后发起 AACP。Hub 在绑定地址匹配且 App 已注册 Binder 时拦截后续 `ConnectL2cap` 能力查询。 |
| 系统界面与音频桥 | 设备互联读取 Hub 状态，通过小米蓝牙的 Provider 提交面板请求，命令经 `PendingIntent` 交给 App。小米蓝牙 `:ui` 和 SystemUI 渲染原生弹窗与超级岛。安全中心和系统设置接入电量、摘要或设置页入口。音质音效页同步绑定耳机的空间音频偏好。 |

## 会话与故障边界

- 用户点融合设备中心降噪后，App 把命令写给耳机，读取确认结果，再同步至 Hub 和面板。入耳事件由 App 接收并通过系统媒体键处理。App 进程退出时，Hub 清除实时控制快照，广播电量与开盖计算仍由 Hub 处理。
- `ConnectL2cap` 拦截依据 Binder 注册状态。App 的套接字在重连期间可以短暂离线，拦截仍有效。App 注册前或宿主重启后的注册窗口由 ROM 原逻辑处理，已建立的 ROM 套接字需要另外验证交接。这一竞争曾在真机上导致设置回报流转向最后建立的通道。 [Hub 迁移真机记录](https://github.com/YeFeng233/HyperPods-X/pull/2)
- 对话感知目前由 App 判定事件，由 `ConversationAudioHost` 对目标媒体音轨施加有时限的 `VolumeShaper`。在既有目标 ROM 的多应用音频设置下，音频焦点试验未产生降音效果。头追由 App 接收和计算姿态，经 `SpatialHost` 提交系统渲染。 [空间音频记录](SPATIAL-AUDIO-TEST.md)

## 源码职责

- `app/` 维护两套界面、设置入口、当前会话、校准与试听。
- `core/protocol/` 维护无 Android 依赖的纯 Kotlin 协议、状态策略和单测。
- `core/wire/` 维护 Binder 事务、常量与载荷定义。
- `hook/` 维护 Java 注入、宿主生命周期、平台接口和 IPC 接线。
