# 折光舱 · Filament

面向 Android 的原生全息展箱。使用 Filament 在 SurfaceView 内绘制白色箱体、VRM 和校准扫描环。前置摄像头输入由 Camera2 和 MediaPipe 在设备上处理。

Filament 2.11.9 在 800 × 1280 的 ThinkView Smart 上用 Raki 舞步验证了动态软阴影。[投影对照](verification/2.11.9/PrismPod-Filament-2.11.9-Raki-Shadow-Comparison.png) · [真机录像](verification/2.11.9/PrismPod-Filament-2.11.9-Raki-Shadow.mp4) · [测量数据](verification/2.11.9/PrismPod-Filament-2.11.9-Raki-Shadow-Report.json)

## 使用

- 800×1280 设备默认全屏展示。长按场景打开暖橙环形菜单，松手后再点选。点地面光轨切正面和左右视角，环形菜单下方可以切换背面和俯视。点场景空白或关闭按钮收起，也可拖动画面。
- 内置 Raki Kazuki 和初音未来 V3。系统文件选择器还可打开带内嵌资源的 VRM。
- 默认站姿待机使用本机 AniMate 0.14.3 中 `PET_IDLE_BASE` 的七段原始 VRMA。保留动作权重，单段循环 45–90 秒后换段，交叉淡化 350 毫秒。
- 轻触头部或身体可触发 AniMate 的原始反应。角色自然待机时也会穿插短动作。滑动超过触摸阈值即可手动转动镜头。
- 可主动开启人脸跟踪并按 Android 系统提示授权。居中短暂停留后，水平可改变最多 22°，垂直最多 12°。设备有旋转传感器时也可启用姿态控制。
- 角色有自然眨眼和随观察者移动的眼神。在全屏展示下，长按打开「设置」，可选择「休息」「坐台沿」「蹲下」或「侧卧」。点「起身」或轻触角色回到待机。展箱安静五分钟后，角色会自动休息。
- 校准游戏依次使用正面、右侧、背面和俯视四个镜头。保持对准完成扫描。原生版的进度与已有的 WebView 版分别储存。
- 舱内菜单的「设置」中可调人脸跟踪、姿态、抗锯齿和 AO，也可返回校准模式。抗锯齿默认关闭，AO 默认开启。支持 sRGB 交换链的低内存设备使用 2× MSAA，其他设备使用 FXAA。低内存设备使用烘焙墙角遮蔽及随脚骨位置和抬脚高度调整的地面接触遮蔽。其他设备配合 Filament 的半分辨率 SSAO。
- 「导入 VRMA 动作」可打开与 AniMate 工坊相同的本地 `.vrma` 文件，最高 16 MB。应用循环播放文件首段人体骨骼旋转和髋部位移。当前会话中切换内置角色可继续播放。点「停止动作」返回常规待机。
- 「工坊 → 音乐」播放本地音频时，角色按播放器的时间戳跳舞。应用用音频开头最多 38 秒估算 BPM、起拍及分段强弱，并按每 16 拍选取舞步。三段内置舞步用各自的原始节拍与变速范围匹配音乐。暂停时淡回待机，继续播放时从当前节拍接上。节拍按钮用于微调舞步。
- 工坊也提供角色和动作入口。成功打开的文件会进入收藏，收藏通过 Android 文档授权访问原文件。
- 「对话」支持输入文字和本地普通话识别，角色嘴部随朗读音量开合。「朗读来源」默认使用本地语音。选择 Edge TTS 后，应用将要朗读的回复发给微软语音服务，以「晓晓」音色合成。Edge TTS 需要联网，免 API Key。断网时直接使用本地朗读，服务失败也会回退。每次朗读重新检查当前网络。
- 取消、切换角色和退出对话会结束当前朗读并重置口型。调试日志记录实际朗读来源、回退原因和从开始请求到音轨出现语音的时间。
- 本机互动支持打招呼、坐下、休息与起身。通用 AI 对话可在「AI 服务」中配置兼容 Chat Completions 的 HTTPS 接口和模型。密钥只保留在当前会话。

## 构建

需要 JDK 17、Python 3.13 和 Android SDK 36。使用 Android SDK Manager 安装 NDK 27.2.12479018 和 CMake 3.22.1，用于编译相机图像转换。Filament 和 glTFIO 固定在 1.75.1。APK 面向 arm64-v8a，最低 Android 8.0，使用 GLES 3。

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。首次构建需要下载 Gradle 依赖。含语音依赖和模型的源码包可直接构建。需要重新拉取原始语音资源时，运行 `python tools/stage_speech_assets.py <下载目录>`。

重新编译移动版材质时，运行 `python tools/build_materials.py <Filament 1.75.1 的 matc 路径>`。修改展箱后运行 `python tools/build_booth.py` 和 `python tools/build_booth.py --prelit`，分别生成动态光照及烘焙版本。鞋底遮蔽纹理由 `python tools/build_shadow.py` 生成。

APK 已包含处理好的角色。从已缩放贴图的 Raki 底包重新生成时，第一步使用主机上的 meshoptimizer 0.25 动态库，后续步骤使用 NumPy 和 Pillow。

```text
python tools/optimize_vrm_indices.py Raki.vrm Raki-ordered.vrm <meshoptimizer动态库路径> --material Raki_Hair_Back --material Raki_Hair_Front --vertex-fetch
python tools/bake_studio_normals.py Raki-ordered.vrm Raki-normals.vrm --material Raki_Hair_Back --material Raki_Skin_Body --material Raki_Skin_Body.Clip --material Raki_Cloth_Dress
python tools/extract_rigid_head.py Raki-normals.vrm Raki-rigid.vrm --material Raki_Hair_Back
python tools/build_studio_mask_draws.py Raki-rigid.vrm raki.vrm
```

最后一步按三角形在透明度贴图上覆盖的区域生成低内存设备使用的索引。后发内部完全不透明的三角形走不透明材质，边缘继续做透明度裁切。打包文件也包含完整的原始绘制列表，供 PBR 渲染和外部导入使用。

初音的前发和双马尾各含一次完全相同的不透明绘制。生成内置版本时按材质名配对，工具逐项核对索引、顶点属性与 MToon 参数，保留原始二进制数据。

```text
python tools/remove_duplicate_draws.py Miku.vrm model-2.vrm --pair 5.zaishitsu8 14.zaishitsu17 --pair 11.zaishitsu14 15.zaishitsu18
```

Edge TTS 使用 Chaquopy 封装的 [edge-tts 7.4.2](https://github.com/rany2/edge-tts/releases/tag/7.4.2)。运行时在首次使用 Edge TTS 时启动。应用用 Android MediaCodec 解码 MP3，并通过现有的 AudioTrack 和口型驱动播放。

## 渲染

- 移动版的发束高光沿两位内置角色贴图的 V 方向变化。Raki 的发顶反射箱顶柔光，宽亮带沿头部弧面延伸。黑色裙料在掠射角下有柔和的纤维反光，鞋面与黄铜扣保留较窄的高光。后发中完全跟随头骨的 16,380 个三角形直接挂到头骨，其余发束继续使用蒙皮和物理骨链。
- 初音的双马尾按每个着色点的视线和发束方向计算宽高光。上衣贴图里的领带使用缎面反光，白衬衫使用高粗糙度漫反射。
- `BoothRenderer.java` 管理交换链、摄像机、白箱照明和资源生命周期。低内存设备使用暖白面光源烘焙、贴地接触影和 30 FPS 目标。sRGB 交换链在显示输出时转换色彩，2× MSAA 保持原生渲染分辨率。低内存设备走 FXAA 路径时，Filament 可按 GPU 负载在 77% 至 100% 的内部比例间调整。其他设备使用球谐间接光、PBR 材质和软阴影。
- 展箱将暖色面光源照到白墙后的一次漫反射和展示开口的环境补光烘焙进顶点颜色。地面延伸到可视区域之外，转动镜头或切换姿势时仍然连续。
- `BoothShadows.java` 按当前骨骼实体采样人体、头发和裙摆，将它们投影到 128×128 遮罩中。材质按距离改变投影软硬，阴影内保留间接光。相同的遮罩会复用已上传的纹理。鞋底接触遮蔽随脚掌转动，在抬脚时淡出。
- `FuiProjection.java` 用场景网格绘制受坐台和角色遮挡的橙色光轨与局部反光。`FuiMenu.java` 将原生文字和触控按钮对齐到渲染相机投影的位置。
- `VrmAsset.java` 解析嵌入资源的 VRM，统一 VRM 0.x 正面朝向。MToon 保留原贴图、透明度和双面设置。移动 Shader 按材质粗糙度、蒙皮法线及观察方向计算高光，区分墙面和地面的补光。Raki 的发束、衣物和身体在低内存设备上使用从原始法线贴图采样的备用顶点法线。普通 PBR 路径使用原始贴图，其他带 UV0 法线贴图的兼容 MToon 材质也可在移动 Shader 中逐像素采样。眼睛和睫毛等贴片保留原亮度。
- `StandingIdle.java` 管理默认站姿、短待机、互动及休息姿势。各剪辑的来源、类型和字节校验值在 `app/src/main/assets/motions` 下的目录清单中。
- 「蹲下」和「侧卧」使用 Unity Humanoid 从 LocomotionEX v1.0 烘焙的姿势。每个角色载入时按骨骼测量脚底或支撑手高度，再将修正量一起混合到姿势过渡中。
- `AvatarMotion.java` 提供程序化待机的回退。`VrmClothData.java` 读取 VRM 的配饰骨链和碰撞体，也可识别模型里命名的头发和裙摆骨骼。
- `AvatarCloth.java` 和 `ClothDynamics.java` 在现有蒙皮骨链上以 60 Hz 施加固定点、段长、重力和惯性约束。头发与衣物使用 VRM 的球体或胶囊碰撞体，缺少配置时用躯干和腿部胶囊近似，并处理地面和台沿接触。约束设计参考 [Chiffon 实现说明](https://github.com/ruyo/Chiffon/blob/da728c59332c91111bf41b0460d2f37a4415940e/Manual/HowItWorks.en.md)。
- 裙摆沿整段骨链检测手臂、手掌、手指和腿部碰撞。每个物理子步会插值碰撞体的位置，裙根维持腰部形状，裙边可随动作摆动并在接触后收稳。
- 缺少碰撞配置的长发会用头部、手臂、躯干、髋部和腿部胶囊检测整段骨链。初音侧躺时，求解器根据头和髋的位置将双马尾引向身体两侧，并保留原来的段长及地面接触。
- `VrmaMotion.java` 将 VRMA 的人体骨骼旋转和髋部位移绑定到当前 VRM 角色，支持原包使用的 16 位归一化四元数。
- `MusicDance.java` 在乐句边界选择舞步，使用约 350 毫秒的姿势混合衔接动作。切换角色时把当前舞步绑定到新角色，继续跟随播放时钟。
- Camera2 的 YUV 图像在原生代码中按裁剪区域和设备朝向写入可复用的 RGBA 缓冲。跟踪时以约 10 Hz 运行 MediaPipe。持续约一秒无人后，使用 16×12 个亮度采样点检查局部运动。局部变化会提前触发识别。画面静止时，距上次识别达到 220 毫秒的下一帧也会触发搜索。`ViewingInput.java` 将人脸位置和旋转传感器数据转换为观察角度。
- `AvatarFace.java` 根据骨骼、表情通道和本机声音播放实现眼神、眨眼和口型。低内存设备只保留实际使用的表情目标。

项目的角色源文件位于 `app/src/main/assets/models`，BlazeFace 模型许可在 `app/src/main/assets/face`。
