# miuix 与 iOS 双界面规范与构建指南

HyperPods-X 提供两套原生级别的界面呈现：深度契合 HyperOS 视觉语言的 **miuix** 主题，以及基于 Glasmio 实现的精致 **iOS** 玻璃拟态主题。

---

## 1. 界面切换与状态共享

- **无缝切换**：在任一风格下的“更多设置 → 外观 → UI 风格”中均可即时切换，设置立刻生效并持久化存储，应用重启后自动保持当前偏好。
- **配置与数据集中管理**：两套主题完全解耦于具体的布局渲染，页面路由、控制项顺序、设备能力过滤等均统一在 `ui/SettingsCatalog.kt` 中维护。
- **状态无缝互通**：两套主题共用底层 `DeviceRepository` 与 `PodsService`，无论通过哪个界面修改降噪、EQ 或进行空间音频校准，耳机状态均实时同步。

---

## 2. 构建依赖准备

iOS 主题引入了开源玻璃拟态库 [Glasmio](https://github.com/NEORUAA/Glasmio) 与 SF Pro 字体。Glasmio 采用 Composite Build 形式引入源码进行编译。

### 2.1 环境准备
- **编译工具**：JDK 21、Android SDK Platform 37.0、NDK 27.1.12297006、CMake 3.22.1
- **自动化拉取**：在项目根目录运行初始化脚本，拉取固定版本的 Glasmio 源码并下载校验 SF Pro 字体：
  ```bash
  python scripts/prepare-ui.py --fonts
  ```

### 2.2 字体校验说明
`--fonts` 脚本会自动从开源镜像下载并校验 SF Pro 常规与斜体字体：

| 字体文件 | SHA-256 校验和 |
| --- | --- |
| `SF-Pro.ttf` | `7270e1593be7b88597d8ab302e4d156a33084c85b8161e042ff6510cdaf10e10` |
| `SF-Pro-Italic.ttf` | `9c80b0d5ec685fc6408c40f8698f7c5f6f8115be3981a5c23e00f11726b20c5f` |

若本地不配置自定义字体，构建流程会自动回退至系统默认字体与 Material 图标，不影响任何功能的使用。

### 2.3 常用构建命令
```bash
# 执行完整测试与设备预览包构建
./gradlew :app:testDebugUnitTest :core:protocol:test :core:wire:testDebugUnitTest :app:lintDebug :app:assembleDeviceTest
```
> **Windows 环境提示**：若工作区路径包含非 ASCII 字符，CMake 可能报告路径异常。可运行 `scripts/build-windows.ps1`，脚本会自动创建临时盘符映射并执行编译。

---

## 3. 界面实现约定

- miuix 设置页复用 Miuix 的 `Scaffold`、滚动标题栏、偏好控件和语义颜色，保留列表分组、窗口安全区和深色模式。两套风格使用各自的素材与渲染器。 [Mishka UI 参考](https://github.com/YuKongA/Mishka/blob/bbd7960527d38c50b330a5e72ff93b605d1df644/docs/ui-guidelines.md)
- iOS 设置页使用 Glasmio、SF Pro 字体及该风格的聆听模式资源。
- 路由、能力筛选和设置项在 `SettingsCatalog` 维护。界面从共享设备状态读取回读值，经现有设置入口提交，通过待确认状态和超时恢复反映写入结果。耳机侧佩戴配置与 Android 端入耳联动有各自的开关。
