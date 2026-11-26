# HyperPods-X 工程文档

| 文档 | 用途 |
| --- | --- |
| [当前架构](ARCHITECTURE.md) | App、Android 蓝牙栈、小米蓝牙扩展和系统界面的职责与链路。 |
| [AACP 宿主迁移路线](roadmap/aacp-host-migration.md) | 阶段目标、所有权切换和真机验收。 |
| [AACP 完整迁移清单](roadmap/aacp-migration-inventory.md) | 会话、设置、事件、后台功能与系统入口的逐项验收。 |
| [专项开发流程](engineering/development-workflow.md) | 功能分析、选型、确认范围和验证入口。 |
| [Agent Notes](../.agents/notes/README.md) | 长期决定的理由、备选方案和复审条件。 |

## 功能与维护

- [原生开盖弹窗与超级岛](NATIVE-POPUP.md)、[融合设备中心](NATIVE-FUSION.md)、[系统蓝牙设置入口](BLUETOOTH-SETTINGS.md)
- [双界面与构建依赖](UI-STYLES.md)、[自动化发布](RELEASING.md)、[诊断日志](LOGS.md)、[素材来源](ARTWORK-SOURCES.md)
- [目标真机环境](DEVICE-BASELINE.md)、[真机联调记录](TEST-REPORT.md)、[空间音频测试](SPATIAL-AUDIO-TEST.md)

`docs/releases/` 是发布流水线读取的版本说明，文件名与 Git 标签对应。`UI-STYLES.md` 与 `ARTWORK-SOURCES.md` 也由构建配置或许可说明引用，维护时保留现有路径。
