# Fiji Image Analysis

Fiji / ImageJ 的 Groovy 脚本：在同一个工具里划定 ROI、复核 Find Maxima 计数，以及测量多通道荧光强度。

## 运行

1. 在 Fiji 中打开 Script Editor（File → New → Script），打开 `Fiji_ROI_FindMax_Intensity_v7.groovy`，选择 Groovy 并运行。
2. 按界面选择图像目录和工作模式：划区域、Find Maxima 计数与人工校正，或荧光强度测量。
3. 按实验设置通道名称、伪彩及显示亮度，并选择需要画细胞、测强度和画背景的通道。首次使用建议在少量复制的图像上验证。

读取 ND2 需要 Bio-Formats。Windows 下的实时 Excel 写入依赖桌面版 Excel；请按脚本提示操作。

## 强度口径

使用原始 Z 层的 ROI 像素进行强度测量，而不是把最大投影的强度当作结果。脚本按原始 ROI 像素总和选最亮层（固定 ROI 且像素数不变时等价于按原始均值排序）。如设置了背景 ROI，使用同一 Z 层的三个背景均值等权平均进行扣除。结果同时记录各测量通道自身最亮 Z 层，以及用于绘制细胞轮廓的参考通道最亮 Z 层上的测量值。共享二维轮廓不等于确认共标。

此仓库仅存放通用脚本和说明。原始图像、实验数据、ROI 结果和实验专用重画脚本不纳入。

