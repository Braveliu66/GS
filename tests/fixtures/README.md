# 本地测试素材

在 Windows PowerShell 中从仓库根目录运行下列命令。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File engines/spirula/sample.ps1
```

首次运行从 [AliceVision 固定快照](https://github.com/alicevision/dataset_buddha/tree/9067f679eb5a772c3e818b7a12dc35882c071858) 下载约 151 MB 的 PNG。脚本先校验这一组源文件的 SHA-256 摘要，再通过 Windows System.Drawing 生成 34 张 JPEG，输出到 `.local/spirula/sample/images`。不需要导入参考相机、特征或点云。再次运行会复用缓存并重写同名 JPEG，请将自己的素材放在其他目录。

## 来源及使用说明

Simone Gasparini, Fabien Castan & Yann Lanthony (2017). [Buddha Dataset, Version 1.0](https://doi.org/10.5281/zenodo.1203283). Zenodo. 该数据集由 [AliceVision](https://github.com/alicevision/dataset_buddha#license) 以 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) 发布。

选取原始 `buddha` 目录 00001 至 00067 的奇数帧，将 2736 × 1540 PNG 缩小到 1280 × 720 并转为质量参数 92 的 JPEG。测试中还会基于这些照片估计相机并生成三维模型。如分享样图、模型或截图，请保留作者、来源、许可证及修改说明。

该样例能验证静态物体的多视角处理链路，不能代表手机低光、透明反光物体、室内漫游或商品去背效果。原图、缩小图和输出模型都不随仓库分发。完整重建命令见 [本地引擎说明](../../docs/SPIRULA.md)。
