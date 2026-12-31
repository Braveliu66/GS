# 拾景技术选型依据

核对基准日为 2026-12-31（UTC）。这是公开资料调研。开发机、手机和试用结果单独记录。论文时间、作者基准、第三方验证和本机实测不可混用。

## 先解决拍得全，再比较重建算法

[2026 年物体引导采集预印本](https://arxiv.org/html/2604.19216v1)的桌面物体实验使用 Redmi K70 Pro 和桌面级 GPU。物体几何、拍摄距离与遮挡影响需要的照片数量。三层各 24 格可以帮助判断方位，填满不代表杯把内侧可见。60–100 张是起测规模。

- [Camera2 多路输出](https://developer.android.com/media/camera/camera2/multiple-camera-streams-simultaneously)允许组合不同画面尺寸。[JPEG 停顿](https://developer.android.com/reference/android/hardware/camera2/params/StreamConfigurationMap#getOutputStallDuration(int,%20android.util.Size))、稳定主摄、持续发热和时间戳须在荣耀 GT Pro 上实测。取景与跟踪用低清帧，原片落盘后复检。相机和惯性传感器的时钟不能假定一致。
- [OpenCV 多视几何](https://docs.opencv.org/4.13.0/d9/d0c/group__calib3d.html)提供估姿、三角化和 PnP。用不同位置的重叠画面启动，后续从已知三维点恢复位置。单目只有相对尺度。遮挡、纯转动及过低视差不计覆盖。[RealityScan 的复查](https://dev.epicgames.com/documentation/en-us/realityscan-mobile/RealityScan-Review-Scan)支持彩色点云与覆盖质量切换。拾景需要另做离线真机验证。
- [CVPR 2026 CONVERGE](https://openaccess.thecvf.com/content/CVPR2026/papers/Chen_Coverage_Optimization_for_Camera_View_Selection_CVPR_2026_paper.pdf)启发补拍优先级。首先针对缺少多视角证据的区域。反光或白墙也会缺点，提示“暂无法判断”，可看原片。
- [PocketGS](https://arxiv.org/abs/2601.17354)的移动端结果涉及 Apple 平台。不能以其运行时间承诺没有 ARCore 的安卓效果。首版在手机上只检查稀疏点云。

## 桌面重建路线

| 候选 | 可核实的证据 | 与本项目的关系 |
| --- | --- | --- |
| FlashSfM＋InstantGS | [FlashSfM 预印本](https://arxiv.org/abs/2612.45186)和[作者复现条件](https://github.com/harryzhangzhx/FlashSfM)给出 RTX 4090 上预热后 13 景的均值。最快设置为 0.95 秒、26.87 dB，较高画质为 1.81 秒、27.41 dB。 | 保留原 M0 验收。官方安装针对 Linux，原生 Windows 需验证构建和相机连通性。计时未包含用户传输、启动、编辑与视频导出。 |
| InstantGS | [官方实现](https://github.com/jonggul2/InstantGS)已经列出 Windows CUDA 和 Vulkan 路线。[论文](https://arxiv.org/abs/2612.29510)和当前代码的训练计时条件不同。 | 先核对实际提交。CUDA 版要求 Ampere 或以上、驱动至少 575。验证安装条件、针孔工作图与特殊 PLY 编码。 |
| Spirula Studio | [v2026.12.30](https://github.com/harry7557558/spirula-studio/releases/tag/v2026.12.30)提供 Windows Vulkan 包。[照片定位模块](https://github.com/harry7557558/spirula-studio/blob/v2026.12.30/src/sfm/README.md)支持 COLMAP 交换，另有训练、分割和导出。 | 先用完整工作流做独立对照，检验最短可用流程，不等价于 FlashSfM 通过。禁用自带网络查看器。 |
| COLMAP 4.2.1 | [Windows 发行包](https://github.com/colmap/colmap/releases/tag/4.2.1)及[重建说明](https://colmap.github.io/faq.html)。 | 控制组和定位失败时的备选。检查分量、共视、正深度、可复核的重投影误差。 |
| PERF-GS Balanced | [官方硬件表](https://github.com/electronicarts/perf-gs#hardware-scaling-mip-nerf-360)给出 30 W、6 GB RTX 4050 Laptop 的九景均值 139.88 秒、结束显存 2.80 GiB。Quality 为 191.41 秒、4.77 GiB。[计时说明](https://github.com/electronicarts/perf-gs/blob/ff964b037ef0bfcceb9d1c139b4a52910430ca79/docs/benchmark-rtx4050.md)排除了加载和导出。 | 比较独立商品去背景。结束显存不代表峰值。先避开需要额外采样纹理的 Ultrafast。 |
| Brush 与 gsplat | [Brush](https://github.com/ArthurBrussee/brush#training)支持 COLMAP 训练和 RGBA。[gsplat](https://github.com/nerfstudio-project/gsplat)提供可编程光栅化。 | 前者作为替补，后者供研究。优先维持一条能复现的产品链路。 |

[OOOSplat 的 Windows 记录](https://github.com/ooolabdev/ooosplat/blob/main/tests/engine-validation/README.md)仅在 RTX 3060 Ti 上试过缩至长边 768 的小数据。自行车样本 32 张里有 25 张被 FlashSfM 注册，却形成 3 个分量。房间也有模型预测出 32 个机位但仍然分成 2 组。不能只看注册率或统计“非空文件”。

## 前馈大模型的使用边界

| 方案 | 可以先验证什么 | 暂不作为默认值的原因 |
| --- | --- | --- |
| [VGGT-μ](https://arxiv.org/abs/2611.36151v2) | 用[预测的相机初值](https://github.com/davnords/VGGT-Mu)辅助困难组，复用真实匹配做三角化和联合优化。 | 预测接口与完整重建不同。核对权重许可。以真实观测重算误差，避免文本占位值。 |
| [DA3 Small / Base](https://github.com/ByteDance-Seed/Depth-Anything-3#model-gallery) | 将相对深度与相机预测作为独立初始化实验，检验弱纹理环境。 | 权重逐个核对。不能把相对深度作为精确量房，也不能把 Small 当作直接生成高斯的版本。 |
| [LingBot-Map](https://github.com/Robbyant/lingbot-map) | 长走廊和有回环的连续图像。 | 原生 Windows、长序列显存和断开后的恢复仍需验证。 |
| [EcoSplat](https://github.com/KAIST-VICLab/EcoSplat) 与 [ZipSplat](https://arxiv.org/abs/2606.05102) | 未来快速候选画面和有限高斯数量下的表现。 | [ZipSplat 代码和模型条款不同](https://github.com/cvg/ZipSplat#license)，预训练权重仅限非商业用途。不能默认放进试用包。 |
| [LoopMap](https://arxiv.org/abs/2612.10865v2) | 借鉴多次采集的对齐和重访思路。 | [单独的使用条款](https://github.com/facebookresearch/loopmap/blob/main/LICENSE)需核对，首版不集成。 |

先尝试改进真实匹配，例如 [ALIKED 与 LightGlue](https://github.com/harry7557558/spirula-studio/blob/v2026.12.30/src/aliked/README.md)，再尝试大模型初值。模型权重预先准备，按引擎隔离环境。仅在相同素材的独立视角、时间、显存、断开次数均达标后才能升级默认配置。

## 高清特写、颜色与模糊

1. [相机运动建议](https://dev.epicgames.com/documentation/realityscan-mobile/Photogrammetry-Camera-Movement?lang=en-US)支持保留多角度重叠。靠近鞋标时保留过渡照片，避免直接从整鞋跳到文字。新增照片估位不等于三维质量已改善。参照 [COLMAP 新视角处理](https://colmap.github.io/faq.html#register-localize-new-images-into-an-existing-reconstruction)复核坐标和点击关联。
2. 原画面求位。再比较本地 U²-Net、用户描改和引擎自带分割。按[PERF-GS 特定提交](https://github.com/electronicarts/perf-gs/commit/ff964b037ef0bfcceb9d1c139b4a52910430ca79)及 [Spirula 的掩码说明](https://github.com/harry7557558/spirula-studio/blob/v2026.12.30/docs/datasets.md#L216-L249)区分忽略像素和监督背景为空。杯把空隙换黑白背景都应透出。SAM 2 可研究传播点选提示，但[官方 Windows 建议](https://github.com/facebookresearch/sam2#installation)涉及 WSL，只作为后续实验。
3. [Mip-Splatting](https://arxiv.org/abs/2311.16493)与 [GS-Filter 新预印本](https://arxiv.org/abs/2612.12680)提示放大时的伪影风险。用多距离环绕复测文字、鞋带和高光。优先试现有引擎抗锯齿，保留抗锯齿标志。[PPISP](https://research.nvidia.com/labs/sil/projects/ppisp/)用于明暗变化的研究，需在最终手机查看器复核。
4. 原融合版只作对照思路。先比较清晰选帧和主动补拍，再对不可重拍素材单测 [PRISM3D](https://arxiv.org/abs/2607.03855) 的 RGB 路线或 [CoMoGaussian](https://github.com/Jho-Yonsei/CoMoGaussian)。[Faster-GS](https://arxiv.org/abs/2602.09999)、[FastGS](https://github.com/fastgs/FastGS)、[3DGS-LM](https://arxiv.org/abs/2409.12892)分别消融。检查真实训练、参数更新、增密次数和时间，避免只接 UI 开关或混用调度。没有证据支持首版同时融合。

## 交付与许可

- [PlayCanvas 格式工具](https://github.com/playcanvas/splat-transform)可将规范高斯转 SOG、SPZ、HTML。[轨迹渲染](https://developer.playcanvas.com/user-manual/splat-transform/image-rendering/)可生成 WebP 帧再编码为视频。网页查看器要另做原片热点。高斯文件不保证电商平台直接支持，参照 [Shopify 媒体规范](https://help.shopify.com/zh-CN/manual/products/product-media/product-media-types)优先交付图片和 MP4。
- [Android 17 局域网](https://developer.android.com/privacy-and-security/local-network-permission)在 target 37 及以上直接访问局域网时按规则申请权限。拒绝后可走 ZIP。WebView 采用[本地资源映射](https://developer.android.com/develop/ui/views/layout/webapps/load-local-content)。
- 使用开源软件、分发软件和分发模型权重分别评估。记录来源、版本、校验值、依赖、可用范围、附带声明和源码义务。[Spirula GPLv3](https://github.com/harry7557558/spirula-studio/blob/v2026.12.30/LICENSE)、[FFmpeg 实际构建](https://ffmpeg.org/legal.html)、第三方解码器和权重分别核查。第三方工具和模型不直接提交到本仓库。
