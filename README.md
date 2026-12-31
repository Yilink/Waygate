<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/icon-dark.svg">
  <img src="docs/icon.svg" width="96" height="96" alt="Waygate icon">
</picture>

# Waygate

**接管 Android 12+ 的打开方式与跨应用跳转**

接管选图/文件 · 域名分流 · 跳转拦截

<p>
  <a href="https://github.com/Yilink/Waygate/releases"><img src="https://img.shields.io/github/v/release/Yilink/Waygate?label=Release&color=0066E6" alt="Release"></a>
  <img src="https://img.shields.io/badge/Android-12%20--%2016-3DDC84?logo=android&logoColor=white" alt="Android 12-16">
  <img src="https://img.shields.io/badge/LSPosed-API%20101%2B-6750A4" alt="LSPosed API 101+">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-0066E6" alt="GPL-3.0"></a>
</p>

**简体中文** · [English](README_en.md)

</div>

---

| 记录 | 改道 | 规则 | 选文件 |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/timeline.jpg" width="220" alt="实时跳转记录"> | <img src="docs/screenshots/reroute.jpg" width="220" alt="点一下即可改道、询问或拦截"> | <img src="docs/screenshots/rules.jpg" width="220" alt="选图/选文件接管与分流规则"> | <img src="docs/screenshots/picker_files.jpg" width="220" alt="选择文件接管面板"> |

## 功能

### 1. 用回顺手的相册和文件管理器
Android 13+ 上，不少应用发图或选文件时会直接调起系统自带的照片选择器或 Files，平时习惯用的相册、MT 管理器往往选不到。

在「规则」页顶部，可以全局或按单个应用接管 **选图 / 选文件**（也支持顺带接管 **安装器**）：
- **直接指定**：发图走顺手的相册，选文件拉起 MT 管理器，装包也可以直接指定第三方安装器。
- **展开列表自己选**：不想固定某一个时，把被隐藏的第三方图库和文件管理器重新放出来按需挑选。
- **单应用例外**：遇到依赖原生目录授权（SAF）的应用，单独设为 **「保持原样」** 就行，互不影响。

<p align="center">
  <img src="docs/screenshots/compare_file_picker.png" width="560" alt="接管前（系统自带 Files）对比接管后（MT 管理器）">
  <br>
  <sub>接管前（系统自带 Files）→ 接管后（MT 管理器）</sub>
</p>

### 2. 按来源 App 和域名分流
跨应用打开链接或自定义协议时，按规则决定交给谁处理：
- **按域名分给客户端或不同浏览器**：比如 QQ 的 `y.music.163.com` → 网易云音乐、Google 的 `accounts.google.com` → Kiwi Browser、Grok 的 `linux.do` → FluxDO。
- **撬开强绑的浏览器**：比如超级小爱的 `mibrowser://` → Via，改道给浏览器时会自动把里面的真实网址提出来打开。
- **指定内部入口**：同一个应用有多个打开入口时，可以直接指定跳到具体哪一个。

### 3. 跳过外链中转页，管住应用互拉
- **外链直达**：内置 21 条常见站点规则（知乎、酷安、微博、微信等），跳过「即将离开」中转页直接进原链接，并继续走你的分流规则；不影响登录和支付回调。
- **每次询问 / 直接拦截**：不想被随便拉起的应用，可以弹窗确认或直接静默拦掉；拦截需要返回结果的跳转时会自动补发取消状态，不会把原应用卡死在转圈界面。

<p align="center">
  <img src="docs/screenshots/compare_unwrap.png" width="560" alt="跳过酷安外链中转提示页直达目标网页">
  <br>
  <sub>接管前（酷安外链中转页）→ 接管后（直达目标网页）</sub>
</p>

### 4. 点记录就能配，不用写正则
不用查包名，也不用写复杂规则。去「记录」页点一下刚发生的跳转，选好范围、条件和目标应用就完了，改完直接生效，不用重启。

---

## 特点

- **只勾一个「系统框架 (`system`)」**：不注入普通应用进程，不占额外内存，避免应用进程内的代码注入检测。
- **纯离线、安装包不到 2 MB**：仅申请读取应用列表权限，无联网与存储权限；跳转记录只存内存不落盘，支持规则 JSON 导入导出。
- **Material 3 界面**：支持深浅色、6 套内置配色和 Android 12+ 壁纸动态取色。

---

## 运行环境

- **系统**：Android 12 – 16（HyperOS 实测，其他基于标准 AOSP 的 ROM 理论兼容，异常欢迎带诊断信息反馈）
- **框架**：LSPosed（需支持 LibXposed API 101+，不支持旧版 LSPosed 1.9.2）

---

## 使用方法

1. 从 [Releases](https://github.com/Yilink/Waygate/releases) 下载安装 APK，在 LSPosed 中启用并**仅勾选「系统框架 (`system`)」**；
2. **重启手机**，打开 Waygate 确认状态为 **运行中**；
3. 切到「记录」页点一下触发的跳转（或右上角 **测试跳转**），直接配置规则即可。

> 说明：Waygate 仅处理跨应用跳转，不干预应用内置 WebView 或同应用内页面跳转；桌面、系统界面、权限弹窗等核心组件默认受保护，不支持拦截。

---

## 问题反馈

遇到机型兼容问题或规则不生效：

1. 打开 **Waygate → 设置 → 顶部状态卡 → 诊断信息 → 复制**（支持预览和关闭附带记录，提交前可自行确认脱敏情况）；
2. 到 [Issues](https://github.com/Yilink/Waygate/issues) 粘贴提交。一般无需手动导出 LSPosed 日志；如核心 Hook 显示 `false`、发生崩溃，或需进一步排查时再附带即可。

---

## 开源协议

[GNU General Public License v3.0](LICENSE)
