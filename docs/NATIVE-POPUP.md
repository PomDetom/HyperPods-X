# HyperOS 原生开盖弹窗与超级岛

HyperPods-X 在小米蓝牙扩展主进程 `com.xiaomi.bluetooth` 中扫描广播、跟踪已绑定 AirPods 的盒盖和电量，并根据前台任务调度展示。底部弹窗由 `com.xiaomi.bluetooth:ui` 中的 `MiuiFastConnectActivity` 渲染，使用 `preloadedFeature` 的 AirPods 快连布局。超级岛由 SystemUI 渲染。

## 广播与盒盖状态

- Hub 的 `ScanEngine` 登记 Apple 邻近配对 `07 19` 与充电盒状态 `07 11` 的 BLE 扫描。历史真机取证中，ROM 未自行登记这两类 Apple 过滤扫描。当前 Hub 在熄屏时暂停自己的扫描，并按已有音频连接与电量来源维护状态。 [Hub 迁移真机记录](https://github.com/YeFeng233/HyperPods-X/pull/2)
- `LidRelayHost` 也接收 Android 蓝牙栈交给原生 Provider 的邻近配对广播，在小米蓝牙进程内直接提交 Hub。Hub 用已绑定设备的身份材料核验广播，解密后由盒盖状态机判定打开、确认和关闭。
- 开盖展示与自动连接分别判断。合盖时 Hub 请求关闭自己的原生提示，并通知运行中的 App 更新兼容展示。控制会话及其可用性见 [当前架构](ARCHITECTURE.md)。

## 前台展示规则

| 开盖时的手机状态 | 原生选项开启 | 原生选项关闭 |
| --- | --- | --- |
| 桌面位于前台，手机已解锁 | 原生底部快连弹窗 | App 兼容电量卡片 |
| 其他应用在前台，手机已解锁 | SystemUI 超级岛 | 静默 |
| 锁屏或熄屏时 Hub 收到开盖事件 | App 通知兜底 | App 通知兜底 |

关闭开盖提示总开关时采取静默处理。兼容卡片和通知兜底由运行中的 App 处理。2026-11-26 的覆盖安装联调确认了桌面与系统设置前台的分流。 [分流验证记录](https://github.com/YeFeng233/HyperPods-X/pull/13)
