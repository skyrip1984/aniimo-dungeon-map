# 伊莫摸蛋助手 · Android 悬浮地图

独立 Android App（最低 Android 8.0 / API 26），原生 Java / Canvas 渲染 **22 张地宫** 与 **1,933 个候选点位**，并内嵌由 [generate_planner_data.py](../scripts/generate_planner_data.py) 生成的单人单钥匙自动路线。

纯离线运行，无 WebView、无网络权限、不读取游戏内存。

## 安装与操作

本地构建产物：`dist/android/AniimoDungeonMap-0.1-android-test.apk`（debug 测试签名，未上架商店）。简要步骤见 [INSTALL.txt](INSTALL.txt)。

- **启动与授权**：首次打开授予「显示在其他应用上层」权限后，再次打开即直接出现粉色水晶蛋悬浮球。
- **悬浮球与侧边菜单**：拖动悬浮球到左右边缘会自动缩进隐藏；点击向画面内侧展开菜单（`选图 / 地图 / 设置 / 关闭`）。
- **悬浮地图操作**：
  - 顶部胶囊：`⋮⋮` 拖动移动、`重选` 切换地图、**一键循环切换路线**（`A后门 → B回门 → C保底/C岩球 → 路线关`）、锁图标进入穿透锁定、`⊞` 显示全图、`↙` 收起为悬浮球。
  - 地图手势：单指拖动平移、双指缩放、单击收起；右侧纵向滑块支持快速局部放大，视野外的 Boss / 出口 / 入口在边缘高亮提示方向。
  - 底部透明度滑块：控制整体浮窗透明度，锁定前后保持一致。
  - 右下角手柄：**直接拖动**调整浮窗大小（支持物理全屏四边拉满）；**长按 0.3 秒**（震动并切换为金色 `✥` 图标）后拖动可**整体移动浮窗**。
- **锁定穿透**：点击顶部锁图标后隐藏边框与所有控件，仅保留右上角小号解锁圆钮，点击位置完全穿透给游戏。
- **设置页**：横屏自适应双栏排版，可切换难度（混沌/恶梦）、路线开关与 A/B/C 选择、各点位开关、默认尺寸/透明度以及重置居中。
- **退出**：从悬浮球侧边菜单「关闭」、设置页「关闭悬浮窗」或系统通知栏操作关闭。

## 本地构建

环境要求：
- JDK 17 以上（本机验证 JDK 23）
- Python 3.10 以上（含 `Pillow`、`numpy`）
- Android SDK Platform 36、Build-Tools 36.0.0

在仓库根目录 PowerShell 执行：

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-23'
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

.\scripts\build_mobile.ps1
# 或手动指定路径：
.\scripts\build_mobile.ps1 -SdkPath C:\Android\Sdk -Python .\.venv\Scripts\python.exe
```

脚本会依次执行：
1. `scripts/prepare_mobile.py`：清理地图外框阴影、提取 `route-planner/data.js` 中的路线为 `routes.json`、校验图标哈希与资产白名单；
2. `:app:assembleDebug` 编译 APK；
3. `:app:testDebugUnitTest` 运行几何边界单元测试；
4. `:app:lintDebug` 代码与资源检查；
5. `apksigner verify` 验证签名，并输出 APK 与 SHA-256 至 `dist/android/`。

> 为避免 Windows 中文用户名导致 Gradle 测试类加载失败，构建目录默认放在 `%LOCALAPPDATA%/AniimoDungeonMap/android-build`，如需更改可传 `-BuildRoot C:/AndroidBuild/Aniimo`。

### 正式签名打包

复制 [keystore.properties.example](android/keystore.properties.example) 为 `mobile/android/keystore.properties`（已被 `.gitignore` 忽略，不会上传 Git）并填入本地 `.jks` 路径与密码后执行：

```powershell
.\scripts\build_mobile.ps1 -Release
```

产物输出为 `dist/android/AniimoDungeonMap-0.2.1.apk`。首次从 debug 测试版切换为正式签名版时，需先在手机上卸载旧测试版再安装。

## 无线调试推包安装

```powershell
adb connect <手机IP:端口>
adb install -r .\dist\android\AniimoDungeonMap-0.2.1-android-test.apk
adb shell am start -n local.aniimo.dungeonmap.mobile/.MainActivity
```
