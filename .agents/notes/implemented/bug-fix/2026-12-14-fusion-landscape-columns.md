# Agent Note: 融合设备中心双栏宽度与滚动区

Status: implemented

## Problem

横屏展开耳机卡片时仅显示设备名、电量和耳机图，滑动无法进入控制区。参考组件 `com.milink.service` 18.2.0.12.2608172246 的 `circulate_headset_detail_root_layout` 在横屏下将 `headsets_control` 切为水平容器，依次放置设备信息、分隔线和独立的 `ScrollView`。默认信息栏宽度为 324 dp。把整个容器压缩到 300 dp 后，右侧滚动区无法获得可见宽度。

## Decision

[卡片适配器](../../../../hook/src/main/java/com/hyper/podsrx/hook/NativeControlPanelAdapter.java) 仅在竖屏单栏结构下应用紧凑尺寸和高度动画修正。横屏交由系统测量双栏，在噪声控制所在的滚动列中识别音量区（横屏 `miplay_volume`、竖屏 `volume_bar`），插入快捷操作。确认插入位置后才隐藏原生入口。

## Alternatives considered

固定两倍卡片宽度会忽略屏幕宽度限定资源和系统内边距。强制改为纵向单栏还需重建视图层级及动画约束。沿用原生双栏可保留系统的测量、滚动和触控行为。

## Consequences

参考组件的平板横屏资源仍有单栏分支，后续适配需同时核对方向和实际视图结构。若 ROM 更换滚动容器或音量区父节点，先对照资源限定符和运行时层级复核[布局与交互](../../../../docs/NATIVE-FUSION.md)，再调整识别逻辑。
