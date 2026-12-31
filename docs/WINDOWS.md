# 拾景 Windows 本地预览

## 双击启动

1. 在 Windows x64 上将便携包完整解压到可写目录。请保留 `.local`、`bin`、`web`、`viewer`、`scripts` 和 `engines` 的相对位置。
2. 双击根目录的 `Start.cmd`。出现终端后，浏览器会打开 [本机工作台](http://127.0.0.1:38380/)。如果浏览器没有自动打开，请查看终端里显示的网址。建议使用新版 Edge 或 Chrome。
3. 按[工作台说明](WEB.md)导入原片。重建需要支持 Vulkan 的 NVIDIA 显卡和驱动。引擎缺失时仍可查看已有作品、导入照片。
4. 使用期间保留终端。关闭浏览器不会终止任务。退出前请等待任务结束，若开启过手机接收，先在工作台停止接收。回到终端按 Ctrl+C 关闭本机服务。

便携版运行需要 Windows 自带的 PowerShell 5.1，无需安装 Rust、Node.js、Python 或 CUDA 开发工具。本机工作台默认只监听回环地址。手机接收按需开启，首次配对请选可信局域网。

**请先备份作品库再替换程序目录。** 默认作品库位于 `.local\library`，包含原片、版本、模型和日志。要换目录使用新版程序，可在停止服务后复制原作品库，或让新程序指向现有作品库。请勿同时让两个工作台打开同一作品库。

## 调整启动参数

以下变量只需在启动程序的进程中设置。相对作品库路径和引擎路径以程序根目录为基准。

| 变量 | 默认值 | 用途 |
| --- | --- | --- |
| `SHIJING_ROOT` | `Start.cmd` 所在目录 | 指定完整应用根目录 |
| `SHIJING_HOME` | `.local\library` | 指定本机作品库 |
| `SHIJING_PORT` | `38380` | 指定回环端口，取值从 1 到 65535 |
| `SHIJING_SPIRULA` | `.local\spirula\v2026.12.30\spirula.exe` | 指定自行核验的兼容引擎。自定义程序会跳过默认程序的固定指纹校验 |

在 PowerShell 中，从根目录执行下列命令可指定独立作品库并改用其他端口。`-NoBrowser` 保持前台服务运行，只打印地址。`-CheckOnly` 只检查路径，不启动服务或浏览器。

```powershell
$env:SHIJING_HOME = 'D:\拾景作品'
$env:SHIJING_PORT = '38381'
.\Start.cmd -CheckOnly
.\Start.cmd -NoBrowser
```

## 从源码安装

以下步骤仅供开发者。需要联网、Windows PowerShell 5.1、curl.exe、支持 zstd 的 tar.exe、Node.js 和 npm.cmd。建议使用 Node.js 24。Git 工作副本会将当前短提交号写入构建环境，源码归档没有 Git 信息时记录为 `source`。请先关闭要更新的本机服务，再从仓库根目录运行。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts\setup.ps1
.\Start.cmd
```

安装流程使用 `scripts\setup-rust.ps1 -Direct` 和 `scripts\rust-env.ps1` 准备项目内的 Rust GNU 工具链、Zig 及汇编依赖。再用 Cargo 锁文件构建 release 服务，校验并安装固定版本引擎，用 `npm.cmd ci` 和 `npm.cmd run build` 构建查看器。执行策略仅对当前 PowerShell 进程有效，脚本不修改系统 PATH。网页工作台使用本地静态资源。可选掩码权重需要单独运行 `engines\masks\setup.ps1`。

## 本机打包

先完成源码构建。打包检查使用本机 Cargo 缓存、桌面 release 程序、静态资源和查看器成品。默认不携带可选掩码权重。只有显式使用 `-WithLocalMask` 时才会校验并包含已安装的 `u2netp.onnx`。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts\package.ps1 -CheckOnly
powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts\package.ps1
```

首次打包需获取并校验[固定版本的 Spirula 许可原文](https://github.com/harry7557558/spirula-studio/blob/v2026.12.30/LICENSE)。存在匹配的 `dist\.cache\spirula-v2026.12.30-LICENSE.txt` 时可加 `-Offline`。打包脚本会在 `dist` 内创建带时间戳的新目录、同名 ZIP 和 SHA-256 校验文件，逐项读回校验 ZIP。程序不会覆盖旧目录、复制作品库或上传文件。不要将已经使用过的便携目录重新整体压缩分享，里面可能包含私人原片。

本机预览包内的 `licenses` 目录保存 Spirula Studio 许可、程序输出的第三方声明、Rust 依赖声明。PlayCanvas 许可位于 `viewer\dist\PLAYCANVAS-LICENSE.txt`。对应的 [Spirula Studio 源码标签](https://github.com/harry7557558/spirula-studio/tree/v2026.12.30)和[构建说明](SPIRULA.md)可供核对。此预览包没有附带完整的第三方对应源码。对外分发前仍需核对对应源代码提供方式、依赖和可选权重的许可条件。
