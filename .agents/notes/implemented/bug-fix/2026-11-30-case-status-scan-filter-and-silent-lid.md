# Agent Note: 充电盒 07 11 前置 Find My 过滤与合盖静默边界

Status: implemented

## Problem

[ScanEngine](../../../../hook/src/main/java/com/hyper/podsrx/hook/ScanEngine.java) 的 `startBox()` 此前仅注册单一的 19 字节、偏移 `0` 的 `07 11` `ScanFilter`。2026-11-30 在真机 HCI 抓包中观测到周边 15 台发射 `07 11` 广播的 Apple 充电盒里有 12 台在厂商数据前置了 4 字节 Find My TLV（`12 02 xx xx`，总长 23 字节，`07 11` 位于偏移 `4`），导致蓝牙芯片卸载过滤（APCF）在到达 [AppleAdvertisement.proximityMessages](../../../../core/protocol/src/main/kotlin/com/hyper/podsrx/protocol/Proximity.kt) 前就将其丢弃。

同期针对 AirPods 5（`A3441`、`0x3020`，未在 Apple 设备绑定 Apple ID 开启“查找”）进行无过滤贴背抓包（nRF Connect + `btsnooz_hci`）确认：开盖 `07 19` 字节 7 从 `0xf9`（`98%`）正常递增到 `0xfa`（`100%`），充电慢属于电芯末端恒压限流；合盖 6 秒后 `07 19` 停止，此后无论是否插电充电，近场（`-62 dBm` 以上）均处于射频静默状态，不发射 `07 11` 或其他 BLE 电量广播。

## Decision

- 在 [ScanEngine](../../../../hook/src/main/java/com/hyper/podsrx/hook/ScanEngine.java) 的 `startBox()` / `boxFilters()` 中保留 19 字节偏移 `0` 的直出 `07 11` 过滤规则，并新增 23 字节 `12 02 ?? ?? 07 11`（偏移 `4`）过滤规则，通过 `Arrays.asList(...)` 交由底层执行 OR 匹配。
- 在 [CaseStatusTest](../../../../core/protocol/src/test/kotlin/com/hyper/podsrx/protocol/CaseStatusTest.kt) 增加前置 `12 02 ec 02` TLV 的提取与解密单测。
- 维持 [CaseStatusCodec](../../../../core/protocol/src/main/kotlin/com/hyper/podsrx/protocol/CaseStatus.kt) 的零值校验 `[8, 10, 11, 15]` 与 [HubHost](../../../../hook/src/main/java/com/hyper/podsrx/hook/HubHost.java) 60 秒读数过期淘汰逻辑不变，并同步更新 [原生开盖弹窗文档](../../../../docs/NATIVE-POPUP.md)。

## Alternatives considered

- **放宽为仅过滤 `0x004C` 全量包再由 Java 层筛选。** 会放行大量非相关 Apple Continuity 广播，使芯片硬件卸载过滤失效并增加蓝牙宿主唤醒开销，因此否决。
- **在 23 字节规则中将前 2 字节掩码全置 `0` 以匹配任意 2 字节前置 TLV。** 可能触发部分控制器对前置零掩码的过滤异常且扩大误唤醒范围；目前抓包均固定为 `12 02`，仅在后续实测发现其他前置 TLV 时再扩展。
- **延长或取消 `STALE_READING_MS`（60 秒），让合盖静默的耳机保留最后一次开盖电量。** 充电期间保留过时读数会误导实际电量判断，因此否决。

## Consequences

- 硬件过滤可稳定接收直出（19 字节）与 `12 02` 前置（23 字节）两类 `07 11` 充电盒状态广播，已通过单测与真机 `dumpsys bluetooth_manager` 及实际命中验证。
- 对于合盖后不发射 `07 11` 的耳机（如未开启 Apple“查找”激活独立广播的 AirPods 5 `A3441`），合盖 60 秒后仍会清空读数，电量仅在开盖（`07 19`）或建连（AACP `0x04`）时更新。
- 复审条件：若后续在已通过 Apple 设备激活“查找”的 AirPods 5 上捕获到近场 `07 11` 广播，且因 `[8, 10, 11, 15]` 非零或前置 TLV 长度变化被拒收，需重新检查 `boxFilters()` 与 `CaseStatusCodec`。
