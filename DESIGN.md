---
version: alpha
name: "Prism Pod Filament"
description: "An open, matte-white display box with a native Android camera console."
colors:
  paper: "#F8F7F3"
  primary: "#242624"
  muted: "#4F5652"
  rule: "#C5CAC2"
  error: "#862A23"
  projection: "#FF852D"
  projectionInk: "#492D20"
typography:
  sans:
    fontFamily: "Android system sans-serif"
rounded:
  control: "6px"
spacing:
  edge: "12px"
omitted:
  - section: components
    reason: "Native controls share the small set of variants described below."
---

# 折光舱 Filament

## Overview

以一米外看真实白箱的感觉为目标。立体的侧墙、后墙、顶面和地面构成画面，明暗和接触阴影交代角色与箱体的位置。手机和 800×1280 固定屏都使用简体中文界面。

## Colors

展箱表面的暖冷差异来自低饱和的间接光和白墙反射。设置、校准及抽屉使用 `MainActivity.java` 的浅纸色控件。场景投影使用 `FuiMenu.java` 的橙色线框、浅杏色选中底和深棕字。展箱的顶点遮蔽由 `tools/build_booth.py` 生成。`tools/build_projection.py` 在深度测试的地面和墙面网格上生成局部橙光。

## Typography

使用 Android 系统中文字体。数值用固定宽度格式呈现角度。界面标题仅用于说明当前扫描任务。

## Layout

SurfaceView 铺满屏幕。展示版默认仅呈现场景。长按画面后，镜头、角色、对话、工坊环绕触点展开，靠近屏幕边缘时将整组控件移入可触区域。镜头模式沿地面光轨呈现左侧、正面和右侧，背面、俯视及设置在投影下方。校准状态把扫描任务放在镜头排下方。工坊和对话固定在底部，列表和对话记录独立滚动，角色随可用视窗重新构图。

## Elevation & Depth

箱体深度由透视、墙角间接光和脚下的柔影形成。界面以细边线区分层级。

## Shapes

面板与按钮共享 6 dp 圆角。单个触控目标至少高 44 dp。

## Components

镜头按钮给拖动、姿态和人脸输入提供等价的操作路径。模型载入会预留提示，加载失败显示可读原因。相机状态清晰标注，关停后返回手动控制。角色支持点按互动和无障碍操作。工坊的选择、试播及失败反馈都通过原生控件呈现。减少动态效果时保持角色放松站姿。

展示模式的设置提供「蹲下」和「侧卧」两个姿势。启用后对应按钮显示「起身」。姿势切换沿用待机动画的约 350 毫秒混合，镜头随角色高度和平面占用平滑调整。

对话面板在同一排控件里提供重听、朗读来源和 AI 服务。「朗读来源」用原生单选对话框保存，启用 Edge TTS 前说明发送的内容，当前来源与回退状态显示在对话面板内。

长按达到系统阈值后，触点的光圈在约 320 毫秒内向外展开，四个选项顺时针依次出现，地面光轨随后淡入。选中镜头时，轨道上的橙色光斑随镜头转向，标记在约 580 毫秒内衰减。点场景空白、中央关闭键或返回键时，投影和反光一起淡出。系统关闭动画时直接显示目标状态。

## Do's and Don'ts

- 保持角色全身可见，让箱壁负责提供纵深。
- 用原生触控和无障碍语义承载菜单。地面镜头节点由场景相机投影到屏幕，菜单光斑投射到触点后的舱内表面。
