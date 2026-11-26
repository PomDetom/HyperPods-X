# AACP 专项开发流程

`dev/aacp-host-migration` 以本地 `main` 为基线，长期集成 [AACP 宿主迁移](../roadmap/aacp-host-migration.md) 的可验收增量。每个增量以可独立验证的行为为单位，使用下面四步收口。

1. **分析功能。** 沿实际入口追踪设备、蓝牙栈、App 和各宿主之间的状态与命令。先看 [当前架构](../ARCHITECTURE.md)、现有测试和相关的 [Agent Notes](../../.agents/notes/README.md)，再记录可复现现象、当前行为、待验证项和验收条件。
2. **寻找最优实现。** 优先复用已有协议、状态策略和系统能力。比较实际可行路径的真机覆盖、并发与故障风险、功耗、兼容性和回滚成本。涉及私有 ROM 接口时，先用目标版本证据确认入口与行为。
3. **方案选择。** 会话所有权、Binder 契约、ROM 抑制、配置迁移和回滚边界需由用户确认。常规实现选择由开发者依据现有代码和验收条件记录并推进。仅在取舍、理由或复审条件具有长期价值时维护 Note。
4. **实现。** 按一个可回归的增量交付。把当前行为写到其权威文档，把验证命令和结果留在交付说明。涉及 Note 的变更与相应实现、测试和文档一同提交。

## 验证入口

| 变更面 | 验证 |
| --- | --- |
| 工程文档、规则与 Note | `git diff --check`，检查变更处的 Markdown 链接与旧路径引用。更改 Notes 时执行 `python scripts/verify-agent-notes.py`。 |
| 协议、Binder、App 或 Hook | `./gradlew :app:testDebugUnitTest :core:protocol:test :core:wire:testDebugUnitTest`。单测优先覆盖受影响的纯策略、载荷、会话交接和失败分支。 |
| ROM 接口、连接与媒体行为 | 在 [目标真机](../DEVICE-BASELINE.md) 按 [路线图中的矩阵](../roadmap/aacp-host-migration.md#真机验收) 验证。以设备上的连接、回报和实际媒体效果为准。 |

当前行为、接口和操作说明由 `docs/` 或对应代码维护。发布备注由 [发布流程](../RELEASING.md) 消费。历史实现和退役文档通过 Git 历史追溯。
