# Agent Notes

`.agents/notes/` 保存代码、测试和工程文档无法清楚表达的长期决策理由、取舍和复审条件。[工程文档](../../docs/README.md) 维护当前架构、接口、操作和路线。任务进度、命令输出、验收历史与变更日志保留在交付说明或对应的工程记录中。

## 生命周期

路径采用 `<lifecycle>/<class>/YYYY-MM-DD-<slug>.md`。

| 生命周期 | 用途 |
| --- | --- |
| `proposed` | 已提出、尚未完整落地的方案，记录可观察的验收条件。 |
| `implemented` | 已交付且有当前代码、测试或配置支持的决策，记录影响与依据。 |
| `rejected` | 已否决的决定，保留原因和重新评估的条件。 |
| `archived` | 已实现决策的冻结记录。归档时增加 `Archived: YYYY-MM-DD`，保留 `Status: implemented`，此后只作历史参考。 |

分类为 `feature`、`bug-fix`、`simplification`、`architecture`、`process`、`testing`。

## 创建和更新

涉及跨模块能力、非显然缺陷、架构迁移、兼容策略、工程流程或测试策略时，先搜索 `proposed`、`implemented`、`rejected` 的相关记录及对应工程文档。已有理由仍适用时沿用原记录。取代旧决定时互相链接，并保留有效的复审条件。

当信息会改变后续工程决策且值得跨任务保留时才新增 Note。普通 UI 修改、机械重命名与一次性验证可直接在交付中说明。Note 与支持它的实现、测试和工程文档同步更新。涉及 Note 的交付说明列出其处理结果和理由。

## 格式与校验

前三行依次为 `# Agent Note: <title>`、空行及状态行。状态行采用 `Status: proposed`、`Status: implemented` 或 `Status: rejected — <reason>`。

- `proposed` 和 `rejected` 使用 `## Problem`、`## Proposal`、`## Alternatives considered` 和 `## Acceptance criteria`。
- `implemented` 使用 `## Problem`、`## Decision`、`## Alternatives considered` 和 `## Consequences`。

更改 Notes 时，从仓库根执行 `python scripts/verify-agent-notes.py`。使用仓库内的相对链接。校验器核对目录、文件名、状态、章节和相对链接目标文件，决策是否值得保留由开发者和评审者按上述规则判断。
