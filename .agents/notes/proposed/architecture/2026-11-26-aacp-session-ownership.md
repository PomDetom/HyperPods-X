# Agent Note: AACP 会话所有权

Status: proposed

## Problem

App 当前持有 AACP 套接字，小米原生 `AirCoreManager` 在支持的型号上也可建连。目标机曾观察到设置回报只送往最后建立的通道。现有 `ConnectL2cap` 拦截依赖 App 的 Binder 注册，注册前或 ROM 已先建连时仍可能出现竞争。长期由宿主执行的功能需要一个可验证的会话所有者。 [真机竞争记录](https://github.com/YeFeng233/HyperPods-X/pull/2)

## Proposal

优先验证复用小米原生会话。若能从该会话取得全部命令、回读及实时事件，并独立于 App 进行恢复和清理，则复用 ROM 的连接生命周期。若能力不完整，验证由 Hub 自建会话，并证明可以阻止原生重连及确认现有 ROM 通道已释放。用户确认所有权路径后更新此记录。 [迁移路线](../../../../docs/roadmap/aacp-host-migration.md)

## Alternatives considered

- **维持 App 持有。** 可沿用现有兼容逻辑，常驻控制仍受 App 进程生命周期约束，作为迁移前的运行方式和版本回滚基线。
- **复用 ROM 会话。** 沿用原生连接与重连，减少持有者切换。可用命令、回调时序和事件订阅受 ROM 私有实现与型号限制。
- **Hub 自建会话。** 可复用项目现有协议和状态策略，直接控制订阅和回读。需要目标设备证明宿主持有套接字的可行性，以及与 ROM 交接的完整性。

## Acceptance criteria

- AirPods 5 与 AirPods Pro 3 在目标 ROM 上，按[迁移范围](../../../../docs/roadmap/aacp-host-migration.md#迁移范围)证明所选路径覆盖各自当前支持的命令、回读和事件。App 进程无需持有连接。
- 能观察 ROM 已连接、掉线重建、宿主重启和热重载时的会话次序。旧所有者确认释放后，新所有者才连接。
- 若 ROM 升级改变建连、释放或事件暴露路径，或新增型号缺少对应能力证据，重新评估这项选择。在结论明确前使用已验证的运行方式。
