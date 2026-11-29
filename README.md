# QuietNext for Android (APK)

QuietNext 的 Android 版本：把桌面版（`../QuietNext-src`，Rust + GPUI）编译为
**wasm32**，在 Android WebView 的全屏 canvas 上运行，界面和数据模型与桌面版同源。

## 架构

```
QuietNext-src/  (Rust 源码，未在此仓库复制)
   cargo build --profile web --target wasm32-unknown-unknown --bin QuietNext
        ↓  QuietNext.wasm
   wasm-bindgen --target web
        ↓  QuietNext.js + QuietNext_bg.wasm
web/  (index.html + JS + wasm + 字体)
        ↓
android/assets/   ← Full-screen WebView 通过 shouldInterceptRequest 提供
        ↓  aapt2 + javac + d8 + zipalign + apksigner
dist/QuietNext-<version>.apk
```

- **渲染**：GPUI 的 wasm 后端（`vendor/zed/crates/gpui_web`），单线程，WebGL/WebGPU、
  指针/触摸、IME 软键盘输入均已支持。
- **存储**：`fdl_core::vfs` 的内存文件系统；整个库快照进 **IndexedDB**
  （`quietnext-library/kv/snapshot`），每 1.5 秒有改动时写一次，重启自动恢复。
  首次启动用内置的入门指南初始化文档库。
- **资源**：`assets` 以正斜杠路径手动写入 APK（aapt2 在 Windows 下会写成反斜杠，
  AssetManager 无法打开）。页面的虚拟源为 `https://appassets.local/`，保证模块脚本、
  WASM streaming 编译与 IndexedDB 都按安全上下文工作。

## 构建

前置：

- Rust + `rustup target add wasm32-unknown-unknown`
- `cargo install wasm-bindgen-cli --version 0.2.129`
- LLVM（clang）：`winget install LLVM.LLVM`
- JDK 21 + Android SDK build-tools 35 / platform android-35
  （本仓库 `tools/` 下已放置便携版：`tools\jdk`、`tools\sdk`）

```powershell
# 1) 编译 wasm 并同步到 android/assets
powershell -ExecutionPolicy Bypass -File .\build-wasm.ps1

# 2) 打包并签名 APK（首次会生成 release.keystore）
powershell -ExecutionPolicy Bypass -File .\android\build.ps1
```

输出：`dist\QuietNext-<version>.apk`（通用 APK，所有 ABI 通用，因为应用本身是 wasm）。

## 与桌面版的差异

移动端没有原生桌面能力，以下功能不可用或不同：

- **云同步（WebDAV / S3）**：浏览器无法开 TCP 连接，设置项仍可填写并保存，但同步会提示
  不支持；`src/sync_wasm.rs` 是占位实现。
- **书签网页标题/描述抓取**：需要 `ureq`，wasm 下已关闭，书签卡片只显示 URL。
- **打印 / PDF 导出（WebView2）**、**系统回收站**、**全局快捷键**、**自动更新**、
  **Finder/资源管理器集成**：桌面专属，未包含。
- **数据表**：当前 wasm 构建没有 SQLite 持久化，新建数据表会报“暂不支持”；已有数据表
  以只读占位显示。若要完全对齐，需要为 wasm 增加一套表格持久化（见下）。
- **真实磁盘文件夹**：文档库位于应用私有存储的 IndexedDB 中，不是用户可见的
  `Documents/QuietNext` 文件夹；同步/分享文件需要通过导出实现。
- **界面布局**：wasm/APK 在窄于 760px（手机竖屏）时侧栏变为**浮层抽屉**，正文占满宽度，
  点遮罩或选中条目后自动收起；760px 以上（平板/横屏）仍是桌面式并排分栏。设置项在窄屏
  且右侧控件放不下时会自动换行（控件移到说明下方），避免英文等较长文案被挤成逐字换行。
  日历在手机上是「上方月历 + 下方活动面板」的上下布局（隐藏迷你日历栏，月/周/日切换移到底部
  面板头部）；平板仍为三栏。复习页在手机上同样是上下布局：牌组/筛选在上，卡片区在下，
  右侧统计隐藏，页头只保留标题与「开始复习」。快捷键页在手机上标题与搜索上下排列，
  每行的「恢复默认/移除」按钮隐藏，说明与键帽并排；设置导航点选后抽屉自动收起。
  月历在手机上 6 周可完整显示（行高压缩，仍可滚动）；每格保留桌面版的信息：日期、完整星期、
  农历（当天有节日时显示红色节日名）。
- **输入**：WebView 启动时请求焦点，模拟器/平板的物理键盘可直接输入；单指触摸拖动由 GPUI
  手势识别为滚动；在触屏宿主（含模拟器）上鼠标拖动会桥接成滚轮滚动，避免被当成文本选择。
  软键盘输入走 gpui_web 的隐藏 IME 文本框，点输入框即可弹出。

## 后续可做

1. 为 wasm 增加数据表持久化：`crates/core/src/table/model.rs` 的 `Base` 手动 serde
   （或引入 `sqlite-wasm-rs`），替换当前 `create_table_in` / `table::sqlite` 的平台缺口。
2. 用 JS `fetch` 实现同步引擎的 wasm 后端（WebDAV 的 PROPFIND/PUT/GET 均可用 fetch）。
3. 用 `Cache API` / OPFS 保存大图片，避免整库快照的内存峰值。
4. 用 binaryen `wasm-opt -Oz` 进一步压缩（当前约 26 MB，APK 约 14 MB）。
