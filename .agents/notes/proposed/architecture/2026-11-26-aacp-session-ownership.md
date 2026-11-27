# Agent Note: AACP 会话所有权

Status: proposed

## Problem

App 当前持有 AACP 套接字，小米原生 `AirCoreManager` 在支持的型号上也可建连。目标机曾观察到设置回报只送往最后建立的通道。现有 `ConnectL2cap` 拦截依赖 App 的 Binder 注册，注册前或 ROM 已先建连时仍可能出现竞争。长期由宿主执行的功能需要一个可验证的会话所有者。 [真机竞争记录](https://github.com/YeFeng233/HyperPods-X/pull/2)

## Proposal

采用 **方案 B：由 `com.xiaomi.bluetooth` 中的 Hub 自建并独占 BR/EDR L2CAP `PSM 0x1001` 会话**（已在 `OS4.0.6.0.XBLCNXM` 真机基线阶段确认选型）。

- **排除方案 A（复用 ROM 会话）的依据**：对实机 `/system_ext/app/BluetoothExtension/BluetoothExtension.apk`（`classes.dex`）静态解析与 AirPods 5（`A3441`）实测确认，`AirCoreManager`（`La2/a;`）仅发送 AACP 1.2 握手与硬编码 `0x34=01`（`Lc2/a;`），缺少 `0x4D` 能力声明和 `0x30/0x31` 身份密钥请求；写入仅支持 `air_anc`（`0x0D`，`Lf2/b;`），解析仅覆盖 `0x0D` / `0x1B` / `0x0A` / `0x06` / `0x04` 五类字段（`Lf2/c;`），不支持 `0x2E` 自适应强度、`0x63` EQ、`0x4B` 对话感知与 `0x17` 姿态流；`AirLocalStorage.isFeatureSupport(..., "ConnectL2cap")` 在 AirPods 5 上返回 `deviceModel is null`（未建立原生通道），且建连时会拉起原生 `WearDetectionManager`（`Ld2/a;`）与 `EarPlaybackPolicy` 冲突。
- **Hub 宿主持有可行性**：`com.xiaomi.bluetooth` 运行于 `sharedUser=android.uid.bluetooth`（UID `1002`），具备 `SYSTEM_FIXED` 的 `BLUETOOTH_CONNECT`、`BLUETOOTH_SCAN`、`BLUETOOTH_PRIVILEGED` 与 `BLUETOOTH_STACK` 权限；ROM 自身 `La2/f;.g` 在该宿主中通过反射 `BluetoothDevice.createL2capSocket(4097)` 建立通道（并配合 `persist.bluetooth.l2cap.connect.fcr.basic.mode.whitelist`）。
- **ROM 抑制与交接边界**：
  - 将 [HubHost](../../../../hook/src/main/java/com/hyper/podsrx/hook/HubHost.java) 中的 `ConnectL2cap` 拦截条件由 `hub.state.appAlive` 扩展为「已绑定设备处于宿主托管模式或 App 存活」，阻断 HFP 连接后延迟 2 s 触发的 `La2/a;.i`（`onDeviceConnected`）新建通道。
  - 若宿主冷启动、启用宿主模式或模块热重载时 ROM 已持有套接字，先经 `BluetoothHeadsetService` 定位 `AirCoreManager` 实例触发断连并清理 `WearDetectionManager`，确认 `Lc2/e;.e()` 关闭旧套接字后，再由 Hub 发起连接。
- **回滚边界**：
  - 试验阶段宿主会话开关默认关闭，保留 App 侧 [ControlSession](../../../../app/src/main/java/com/hyper/podsrx/device/ControlSession.kt) 作为完整回滚基线直至第 11 阶段收尾。
  - 启用或回滚切换前先阻断旧所有者接受新写入、关闭套接字、递增会话代次并清除佩戴暂停归属、音轨降音包络与姿态订阅，再放行目标所有者。

详情与第一阶段基线见 [迁移路线](../../../../docs/roadmap/aacp-host-migration.md) 与 [真机基线记录](../../../../docs/TEST-REPORT.md)。

## Alternatives considered

- **维持 App 持有。** 可沿用现有兼容逻辑，常驻控制仍受 App 进程生命周期约束，作为迁移前的运行方式和版本回滚基线。
- **复用 ROM 会话（已否定）。** 仅覆盖 1 项写入和 5 项回读，缺失 `0x2E` / `0x63` / `0x4B` / `0x17` / `0x31` 且受型号云控与 `WearDetectionManager` 副作用约束；若后续 ROM 版本原生完整开放 AACP 1.3 与全量能力再重新评估。
- **Hub 自建会话（已选定）。** 复用 `core/protocol` 现有 `Aacp`、`ControlCommands` 与 `EarPlaybackPolicy`，直接掌控握手、订阅、回读与单会话生命周期；需在后续阶段完成宿主 `createL2capSocket(0x1001)` 实测与 ROM 旧通道释放验证。

## Acceptance criteria

- AirPods 5（`A3441`）与 AirPods Pro 3（`A3065`）在目标 ROM 上，按[迁移范围](../../../../docs/roadmap/aacp-host-migration.md#迁移范围)证明 Hub 自建路径覆盖各自当前支持的命令、回读和事件，App 进程无需持有连接。
- 能观察 ROM 已连接、掉线重建、宿主重启和热重载时的会话次序；旧所有者确认释放后，新所有者才连接。
- 若 ROM 升级改变 `AirCoreManager` / `BluetoothDevice.createL2capSocket` 建连、释放或白名单行为，或新增型号缺少对应能力证据，重新评估这项选择。在各阶段验证通过前保留当前已验证运行路径与回滚开关。
