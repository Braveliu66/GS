# Spirula Studio 本地引擎

## 设计

由 Windows PowerShell 调用固定版本的 Windows Vulkan 程序。工作台传入 JPEG 目录、独立输出目录、拍摄模式和处理档位。原片只读。输出保留相机和稀疏点云、各阶段日志、计时和失败原因。导出模型通过格式检查后才发布为 `model.ply`。

安装和运行分离。安装脚本校验官方发布包，运行阶段不下载权重、不启动训练网页查看器、不上传素材。引擎程序、测试素材和生成结果留在本机，源代码仓库保留可复现的脚本、说明与来源。

## 从源码验证

在 Windows x64 上使用 PowerShell 5.1、系统自带的 curl.exe 及支持 Vulkan 的 NVIDIA 显卡。下面两个安装步骤需要联网。脚本只在仓库的 `.local/spirula/` 写入程序及测试素材。命令中的执行策略只对启动的 PowerShell 进程有效。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File engines/spirula/setup.ps1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File engines/spirula/sample.ps1
$source = (Resolve-Path .local/spirula/sample/images).Path
$outputDir = Join-Path (Get-Location) ('.local/spirula/test-' + [guid]::NewGuid())
powershell.exe -NoProfile -ExecutionPolicy Bypass -File engines/spirula/run.ps1 -Images $source -Output $outputDir -Preset quick -Mode object -MaskMode off
Get-Content -LiteralPath (Join-Path $outputDir 'report.json') -Raw -Encoding UTF8
```

[官方 Windows Vulkan 发布](https://github.com/harry7557558/spirula-studio/releases/tag/v2026.12.30)的版本为 2026.12.30，构建号 6063260。安装时校验压缩包和程序，每次默认启动前再校验程序。

| 文件 | SHA-256 |
| --- | --- |
| spirula-2026.12.30-windows-vulkan-x86_64.zip | `a30e5b9acdc11027516f3041799c8f7107d5db044ba037a3910d90bfe770c7d9` |
| spirula.exe | `20710653b224fb12997217b23f835af5e655b41eb8cc36d6683402798e5e5063` |

可把环境变量 `SHIJING_SPIRULA` 设为自行核验的可信程序绝对路径。指定此变量会跳过默认程序的固定哈希检查。其他版本可能变更参数和输出格式。程序、可选权重与源代码的条款需分别核实，参见[上游许可证](https://github.com/harry7557558/spirula-studio/blob/v2026.12.30/LICENSE)和 `spirula.exe --licenses`。

## 调用约定

- 每次运行传入单层 JPEG 文件夹和独立空输出目录。目录允许含中文和空格。程序拒绝输出到输入目录下，避免混用旧结果。少于 4 张照片时会停止并提示。4 张仅为脚本下限，实际重建仍要求清晰的多视角重叠。
- 两种模式都保留原环境用于相机定位。物体模式在不超过 24 张时尝试所有图像对，空间模式优先筛选有重叠的图像对。空间模式始终在全图训练，物体模式可启用下述去背景。两种模式均不保证尺寸精度。
- `sfm auto` 固定 SIFT、暴力匹配和 OPENCV 镜头。初次未定位完整时额外尝试一次，最多 80 张时扩大到所有图像对，放宽匹配筛选。只有新模型定位更多照片且误差不超过 2 px 和 `max(1 px, 首次平均误差 × 1.5)` 时才替换可用首轮结果。低于 4 张有效照片或 10 个点的结果不参与训练。
- 只训练选中重建的最大连通分量 `sparse/0`。保留其余分量。重试在已有照片上重新匹配，未生成遮挡区域。始终关闭网页查看器、LPIPS 权重下载和输入旁的缩小图缓存。此设置未做系统级网络隔离。训练使用 CPU 内存缓存照片，超大图集应关注内存和磁盘余量。

| 档位 | SfM 长边上限 | 训练长边上限 | 训练步数 | 高斯数量上限 |
| --- | ---: | ---: | ---: | ---: |
| quick | 1280 | 960 | 3000 | 150000 |
| standard | 2048 | 1600 | 8000 | 350000 |
| quality | 3200 | 2048 | 15000 | 600000 |

标准输出每次切换阶段时写一行 `SHIJING_STAGE <stage>`。顺序是 prepare、sfm、可选 repair、可选 masks、train、ply、sog、done。退出码 0 表示至少有完整 PLY。发生阻断错误返回非零，若已创建任务目录则检查 `report.json` 的 `stage` 与 `error`。

| 相对输出路径 | 内容 |
| --- | --- |
| `report.json` | UTF-8，含 `status`、`stage`、`warnings`、`unregistered`、`attempts`、`selected`、`timings` 和 `elapsed_seconds`。其中 `total` 是输入总数，`registered`、`points` 与 `mean_error_px` 指主分量。平均误差按轨迹观测次数加权。`components` 是选中轮次的稀疏分量数。 |
| `sfm/`、`repair/` | 特征、匹配与 COLMAP 稀疏模型。选择结果见 `selected`。对应 `sfm.log`、`repair.log`。 |
| `mask-images/`、`masks/` | 可选，当前任务内主分量的工作图和同尺寸黑白 PNG。对应 `masks.log`。 |
| `training/` | 训练配置、坐标变换、未旋转的原生模型和训练记录。对应 `train.log`。 |
| `model.ply` | 二进制小端高斯 PLY。校验属性、实际记录数和精确字节长度后发布。`splats` 为导出数，`training_splats` 为上游训练记录里的数量。 |
| `model.sog` | 可选 SOG v2。校验元数据中的数量和归档引用。导出失败会保留 PLY 并提示。 |
| `cameras.json` | `coordinate_system` 为 `supersplat_y_up`。数组 `cameras` 按 `name` 关联原片，含 `position`、`forward`、`up`、宽高、焦距、主点和四项畸变系数。 |

相机坐标根据 [COLMAP](https://colmap.github.io/format.html) 图像外参计算，经 `train_from_world` 和 [Spirula 的 SuperSplat 轴变换](https://github.com/harry7557558/spirula-studio/blob/v2026.12.30/src/checkpoint/SplatYUp.h) 写成与导出文件一致的坐标。若查看器额外旋转模型，也要对相机应用相同旋转。可选的 `target` 是投影距画面中心不超过短边 15%、至少 3 个视角匹配、平均误差至多 1 像素的最近中心稀疏点。`target_track` 和 `target_error_px` 描述该点。它可能在背景上，不能视作商品表面的精确定位。

## 物体去背景

先运行一次可选的权重安装。此步骤下载 4,574,861 字节的 ONNX 文件，之后本地推理不需要联网。使用 Windows PowerShell 5.1 调用系统内置的 [Windows ML](https://learn.microsoft.com/en-us/uwp/api/windows.ai.machinelearning.learningmodel.loadfromfilepath)，CPU 推理，不依赖 Python 或单独安装的 ONNX Runtime。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File engines/masks/setup.ps1
$masked = Join-Path (Get-Location) ('.local/spirula/object-' + [guid]::NewGuid())
powershell.exe -NoProfile -ExecutionPolicy Bypass -File engines/spirula/run.ps1 -Images $source -Output $masked -Preset quick -Mode object -MaskMode auto
```

默认 `-MaskMode auto`。在物体模式下，首次定位和重试均完成后，脚本对已定位工作图运行 U²-Netp，清除小块独立误检，再以 Spirula `centered-object`、`--mask-mode segment` 训练。使用原始分辨率蒙版约束背景透明度。导出时再次检查各高斯中心在其他相机上的蒙版支持。若该检查将删除过半的记录，则放弃过滤并提示，保留已训练的蒙版模型。原生训练结果仍在版本目录内。对透明、细小、细长、反光、多件组合或存在严重遮挡的物体，可能需要人工修正。

修正图存于独立目录，以工作图**完整文件名再加 .png** 命名。例如 `000001.jpg` 对应 `000001.jpg.png`。请按工作图像素尺寸绘制不透明的黑白 PNG，白色保留、黑色清除。灰度采用 128 阈值。对同一批照片重建时传 `-MaskOverrides <修正目录绝对路径>`，优先使用这些修正，其余照片自动生成。若能提供每一张已定位图的蒙版，可跳过权重安装。用户蒙版不做小块清理。

`mask_status` 最终为 `applied`、`off`、`space`、`unavailable` 或 `fallback`。未安装时保留完整场景。任一分割异常、蒙版格式错误或蒙版训练失败时提示并回退全图训练。若首轮训练已经创建目录，回退结果放在 `training-full/`，对应 `train-full.log`。查看 `training_dir`、`mask_count`、`mask_override_count`、`mask_pruned` 了解最终采用的训练目录、蒙版数、修正数和过滤掉的高斯数。

安装脚本从 [rembg 发布](https://github.com/danielgatis/rembg/releases/tag/v0.0.0) 获取 [其会话代码指定的 U²-Netp 文件](https://github.com/danielgatis/rembg/blob/main/rembg/sessions/u2netp.py)。SHA-256 为 `309c8469258dda742793dce0ebea8e6dd393174f89934733ecc8b14c76f4ddd8`。默认位置为 `.local/spirula/masks/u2netp.onnx`，也可用 `SHIJING_U2NETP` 指向相同校验值的本机文件。

[原模型源码](https://github.com/xuebinqin/U-2-Net/blob/master/LICENSE)采用 Apache-2.0，[rembg 源码](https://github.com/danielgatis/rembg/blob/main/LICENSE.txt)采用 MIT。尚未核实 ONNX 转换权重及其训练数据对商业使用与再分发的单独授权。本项目不随包分发权重。商业发布前需重新核实，或采用已获授权的权重和数据。

## 实机记录

Windows x64，RTX 5070 12 GB，驱动 621.40，原生 Vulkan，6 个 CPU 线程。[样例及署名](../tests/fixtures/README.md)中的 34 张 1280 × 720 JPEG 共 4,579,215 字节。首次单独探索使用 1200 步，求位 10.46 秒，训练 20.10 秒，双导出共 0.51 秒。以下是经过预热后的各档一次全环境实测，计时从脚本进入任务到发布结果，磁盘为所有任务产物的逻辑字节总和，使用十进制 MB。

| 档位 | 首轮 + 重试 / 秒 | 训练 / 秒 | 双导出 / 秒 | 总计 / 秒 | 导出高斯 | PLY / MB | SOG / MB | 任务目录 / MB |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| quick | 2.55 + 5.85 | 9.57 | 1.04 | 19.58 | 48354 | 11.99 | 2.08 | 58.05 |
| standard | 2.67 + 6.65 | 53.71 | 3.12 | 66.66 | 350000 | 86.80 | 8.17 | 214.05 |
| quality | 2.59 + 5.93 | 131.38 | 8.32 | 148.76 | 599984 | 148.80 | 12.13 | 342.03 |

三档首轮均注册 28/34，重试均注册 34/34，得到 1 个连通分量、11209 个稀疏点，平均重投影误差 0.2513 px。所有照片均有中心候选点。标准档另验证了中文目录、文件名以及输入文件运行前后的 SHA-256。空目录和复用已有输出路径都被拒绝。测试中质量档出现训练记录为 600000、原生和导出 PLY 同为 599988 的差异。修改为双 PLY 互校后重跑得到表中结果。无留出相机，未评测新视角画质。单个公开样本无法预测手机实拍的时长和成功率。

另测物体去背景。首次全自动处理 34 张，CPU 推理及工作图准备约 4.87 秒。加入跨视角检查后用 33 张自动蒙版和 1 张同名覆盖蒙版复验，quick 全程 25.22 秒，其中蒙版处理 4.72 秒，跨视角检查 0.39 秒，过滤 120 个高斯，最终 48234 个高斯。PLY 11.96 MB，SOG 2.05 MB，任务目录 62.79 MB。黑底、白底及侧面浏览均已核对，仍可能有局部轮廓模糊。错误尺寸的覆盖图会触发全环境回退，另测 34 张全部由覆盖图提供时可在缺少权重的情况下完成蒙版准备。

## 失败排查

- 先查看对应阶段的日志。SfM 退出 2 表示无可用重建，退出 3 表示部分结果。脚本会读取可用分量并检查误差。若 `unregistered` 非空，在未定位照片左右增加过渡视角，保持稳定光线和焦距。
- 若设备初始化失败，检查 Vulkan 能否识别 NVIDIA 显卡。大场景内存不足可先用 quick。批量输入应留意系统内存与输出盘空间。
- 若导出校验失败，保留 `training` 和 `pending.*` 供诊断，检查 `ply.log` 与 `sog.log`。每次重跑使用新目录。训练配置和日志可能含本机绝对路径，分享前应单独筛选。
