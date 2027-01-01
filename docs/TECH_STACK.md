# tortix 技术栈选型（App 模式 · 手机 / 平板 · 独立 Linux 体验）

日期：2026-12-31　承接 [PLAN.md](PLAN.md)
已定决策：App 模式先行，目标是把手机或平板当成一台独立的 Linux 设备使用 —— 开机进 Linux 桌面，Android 尽量不可见。
标注约定：【事实】= 已核实的公开信息；【判断】= 我的技术判断；【待测】= 需 M0 实测校准。

---

## 0. 结论速览

| 层 | 选型 | 关键理由 |
|---|---|---|
| 宿主 App | Kotlin 2 + Jetpack Compose；**minSdk = targetSdk = 28** | targetSdk 28 是 Termux 的同款做法：系统仍允许执行 App 数据目录里的程序，rootfs 里上千个可执行文件才能跑 |
| 运行时 | **proot**（Termux 维护的 Android 分支，NDK 静态编译为 `libproot.so`） | SELinux enforcing 下普通 App 不能挂载，namespace 容器在通用机型上走不通；proot 是唯一零配置路线 |
| 发行版底座 | **Debian 13 (trixie) arm64**（`mmdebstrap` 构建）；三档：base / desktop / dev | 已定（2026-12-31）。`firefox-esr` 是原生 deb，不受 Ubuntu 的 snap 限制；没有 Canonical 商标约束；Xfce 4.20、Python 3.13 |
| 桌面环境 | **Xfce 4.20** 默认 + Fcitx5 中文输入 + Onboard 触屏键盘 | 轻、稳，手机 SoC 上流畅；GNOME / KDE 只作平板可选项 |
| 显示 | **Termux:X11**（GPLv3，作为独立伴生 App，经标准 X11 socket 连接）；**Web 桌面**：Xvnc（GPLv2，TigerVNC）+ websockify（LGPLv3）+ noVNC（MPL 2.0），全在镜像内 | Android 上最成熟的 X server，2026-12 仍在日更；硬件键鼠 / 触控笔 / 内置键盘 / DPI 缩放齐备。Web 桌面用于远程访问和无显示端场景 |
| 自研显示（后续） | Xvfb（MIT）+ XDamage 抓帧 + XTest 注入 + Android 侧 EGL 合成；GL 用 virglrenderer（MIT） | 想做成单 App 且不受 GPLv3 约束时的替代路线 |
| GPU 加速（可选） | Mesa：llvmpipe 默认；Adreno 用 Turnip（KGSL 后端）+ Zink；Mali 看 Panfrost / Panthor | 能否启用取决于具体 GPU 代际与内核接口 |
| 音频 | PulseAudio（LGPL）在 Android 侧用 `module-sles` / `module-aaudio`；Linux 侧只装客户端库 | Termux 同款方案，成熟 |
| IPC / SDK | 控制面 gRPC over UDS（protobuf）；数据面 memfd 共享内存通道；Kotlin / C++17 / Python 3 | 一份 IDL 生成三端 SDK；大块数据零拷贝 |
| Gateway | Kotlin（Android API）+ C++（NDK：厂商 SDK、共享内存） | 唯一"懂 Android"的一层 |
| 用户态 init | tortix-init（Rust）+ TOML 服务定义 + tortixctl | 没有 systemd |
| AI | ONNX Runtime / PyTorch（CPU，Linux 侧原生）；NPU / GPU 经 Gateway 在 Android 侧调用厂商栈 | 厂商 NPU 库是 bionic 链接的，只能在 Android 侧加载 |
| 包管理 | apt + 自建仓库 + alpkg | 无特权跑不了 snapd、FUSE、bubblewrap |
| 构建 | Apple Silicon Mac + Docker（原生 arm64）构建 rootfs；NDK r27+ / CMake 编译 native；cargo-ndk 编 Rust | 无需 qemu 模拟 |
| 分发 | 自有站点 / GitHub Releases 直接装 APK；平板可用 adb 配成设备所有者进"专用模式" | targetSdk 28 进不了部分应用商店 |

---

## 1. 决定选型的硬约束

这几条不是偏好，是 Android 给无 root App 划的边界，每一条都对应上面的一项选择。

| 约束 | 事实 | 对选型的影响 |
|---|---|---|
| W^X | 【事实】targetSdk ≥ 29 的 App 不能执行 App 数据目录里的文件；Termux 因此一直 targetSdk 28（issue #1072）。据公开分析，Android 16 的 AOSP 策略仍保留这一例外，但 Android 16 上 Termux 有零散兼容问题【待测】 | minSdk = targetSdk = 28；走自有渠道分发 |
| SELinux enforcing | 【事实】普通 App 无法 mount / pivot_root / chroot；Termux:X11 文档对 chroot / unshare 场景写明要先 `setenforce 0` | 运行时只能 proot；我们不降低 SELinux |
| 无 systemd | PID 1 是 Android init，第三方 App 环境里不可能有 systemd | 自研 init |
| 无 FUSE、无特权 | 没有 `/dev/fuse`，不能 mount | snap、flatpak、AppImage 直跑、sshfs 不可用；docker / podman 不可用；浏览器要 `--no-sandbox` |
| 幻影进程限制 | Android 12+ 对 App 子进程总数设上限（默认全系统 32 个） | 需一次性配置关闭（见 §5） |
| 后台限速 | 【事实】部分 ROM 给不在前台的 App 更少 CPU 时间，Termux:X11 文档专门提到并提供 sharedUid 变体规避 | 运行时与显示必须在同一个 App；平板建议"专用模式"常驻前台 |
| 无 GPU 直通保证 | 用户态 Mesa 驱动能否接管取决于 GPU 代际与内核接口 | 默认软件渲染，GPU 加速按机型启用 |

---

## 2. 架构

```
+---------------------------- Android（SELinux enforcing）----------------------------+
|  我们的 App（targetSdk 28，同一 UID 的进程组）                                      |
|                                                                                     |
|  ┌──────────────┐   ┌──────────────────┐   ┌──────────────────┐                    |
|  | Kotlin 宿主    |   | proot（libproot.so）|→ | Debian 13 rootfs     |                   |
|  | Compose 设置   |   | ptrace 拦截系统调用 |  | tortix-init（Rust）  |   Xfce 会话       |
|  | 前台服务       |   └──────────────────┘   |  ├ Xfce + Fcitx5    |   (X11 客户端)     |
|  | 键盘 / 快捷菜单 |            │             |  ├ Onboard         |        │           |
|  └──────────────┘            │             |  ├ sshd / 文件 / AI |        │           |
|  ┌──────────────┐   ┌────────┴─────────┐   |  └ tortixctl / SDK  |        │           |
|  | Gateway       |   | PulseAudio       |   └────────────────────┘        │           |
|  | Kotlin + C++   |   | module-sles      |                                 │           |
|  | 相机/USB/传感器 |   │ module-aaudio    |                                 │           |
|  └──────────────┘   └──────────────────┘                                 │           |
|  原生库：libproot.so · libgateway.so · libtortix_ipc.so · PulseAudio 模块   |           |
+--------------------------------------|--------------------------------------|-----------+
                                       | X11 协议（Unix socket，/tmp/.X11-unix）
                              ┌────────┴─────────┐
                              | Termux:X11        |   伴生 App（GPLv3，独立进程）
                              | 显示 + 键鼠 / 触控  |   不链接其代码，只经标准协议和 Intent 交互
                              └──────────────────┘
```

设计要点：

- 运行时、网关、音频都在我们自己的 App 进程组里，避免"不在前台就被限速"。
- Termux:X11 只做显示端，经标准 X11 socket 连接，法律上和技术上都是独立程序。
- Linux 侧是干净的 Debian 13：我们自己的组件（tortix-init）打成 `.deb`，构建时安装进镜像。

---

## 3. 各层选型说明

### 3.1 运行时：proot

- 选 Termux 维护的 proot 分支（上游 PRoot + Android 补丁，最近提交 2026-12-30），NDK 静态编译，随 APK 放在原生库目录。
- 启动参数要点：`--kill-on-exit`、`--link2symlink`、`-r <rootfs>`、绑定 `/dev` `/proc` `/sys` `/sdcard` `/storage`、`--shared-tmp`（让 X11 socket 目录对 proot 内可见，Termux:X11 文档要求）、`PROOT_TMP_DIR` 指向 App 私有目录。
- 损耗特征：CPU 密集几乎无损；系统调用和文件 IO 密集场景变慢【待测】。

被排除的路线：

| 路线 | 排除原因 |
|---|---|
| namespace 容器（rootless podman 等） | SELinux 挡住挂载，除非 `setenforce 0`：每次重启失效，且降低系统安全性 |
| Podroid | 【事实】它走 QEMU / pKVM 虚拟机（自带内核）：非 pKVM 机型是软件模拟，且失去"融合"能力（跨系统 API、共享外设） |
| AVF 虚拟机（Android 自带 Linux 终端） | 仅部分机型，同样不是融合 |
| Termux 原生包（bionic） | 没有 apt / Ubuntu 生态，不符合"独立 Linux 系统"目标 |
| 链接器级路径重写（fakechroot 类） | 对 apt / dpkg 这类需要伪 root 行为的程序不可靠 |

### 3.2 宿主 App

- Kotlin 2.x，Compose（Material 3）做首次配置、设置、权限引导；compileSdk 35+，targetSdk 28。
- 组件：前台服务（常驻运行时）、开机自启（`BOOT_COMPLETED`）、设为 Home 桌面（可选）、**平板专用模式**：用 adb 配成设备所有者后 `startLockTask` + `setPersistentPreferredActivity` + `setKeyguardDisabled`，开机直进 Linux 桌面。
- 性能：桌面可见时 `FLAG_KEEP_SCREEN_ON`；长任务用 `PerformanceHintManager`（API 33+）申请持续性能。
- 恢复用终端：WebView + xterm.js（MIT）接本地 PTY，不引入 GPL 终端控件。

### 3.3 桌面与显示

- **Xfce 4.20**：`xfce4-session` + `xfwm4` + `xfce4-panel` + Thunar；首次启动按 Android 屏幕密度写入 `~/.Xresources` 的 `Xft.dpi`（96 × density），并给 X server 传 `-dpi`；预置中文语言包、加大面板与窗口按钮以适配触控。
- **输入**：
  - 硬件键盘 / 鼠标 / 触控笔：Android 处理后由 Termux:X11 转成 X 输入。
  - 中文：Linux 内跑 Fcitx5 + 中文引擎（rime / 拼音插件），稳定可靠；Android 输入法经 Termux:X11 转发作为补充。
  - 触屏键盘：Onboard（GTK）+ Termux:X11 内置键盘。
- **浏览器（开发者默认）**：**Chromium**（Debian 官方包），Firefox ESR 保留备用。不用 Edge 的原因：**微软官方没有 arm64 Linux 版 Edge**——`packages.microsoft.com/repos/edge` 的 Release 声明 arm64，实际只有 amd64 包（已核实）。与 Edge 同为 Blink 内核，Chrome 商店扩展 / DevTools 一致。proot 无 user namespaces，沙箱需 `--no-sandbox`（经 Debian 官方机制 `/etc/chromium.d/` 注入并设为默认浏览器）。
- **浏览器 NPU 加速（如实评估）**：当前平台不可行。Edge 的 NPU 功能是 Windows 独占；Chromium WebNN 在 Linux 仅 CPU 后端；手机 NPU（QNN/NNAPI）只能从 Android 侧调用。路径是 M2 的 Gateway AI 桥：Linux 应用经 Android 调 NPU，以本地 API（如 llama.cpp OpenAI 兼容服务）供 Web/应用消费。
- **GPU 加速（按机型）**：Adreno（高通）→ Turnip + Zink；Mali（联发科 / 三星 / 谷歌）→ Panfrost / Panthor，取决于内核接口是否匹配；麒麟 Maleoon 无开源驱动。默认 llvmpipe，Xfce 可流畅运行。
- **视频**：默认软件解码（1080p 可行）；硬解走 GStreamer ↔ Gateway ↔ MediaCodec 桥。
- 被排除：Wayland 原生桌面（Android 侧没有现成后端，列为中远期自研项）；VNC 作为日常本机显示（画质与延迟不如 Termux:X11）。VNC 保留为 **Web 桌面** 远程入口：Xvnc + noVNC 全在镜像内，不依赖伴生 App，浏览器即客户端。

### 3.4 音频

- Android 侧跑 PulseAudio（bionic 编译，LGPL），加载 `module-sles-sink` / `module-aaudio-sink`（低延迟），以 UDS 暴露 native 协议。
- Linux 侧只装 `libpulse` 客户端和 ALSA 的 pulse 插件，`PULSE_SERVER=unix:/run/tortix/pulse/native`。
- 蓝牙音频由 Android 处理。

### 3.5 跨系统 IPC 与 SDK

- **控制面**：gRPC over 文件型 UDS（放在 App 私有目录并绑定进 rootfs；不用抽象命名空间 socket，避免被其他 App 抢占）。
- **数据面**：`memfd_create` 共享内存环形缓冲，fd 经 `SCM_RIGHTS` 传递，原子索引 + eventfd 通知。
- **媒体面**：相机帧用 `AHardwareBuffer` → dmabuf fd → Linux 侧 mmap。
- **三端 SDK**：Kotlin（经 AIDL 供第三方 App 接入）、C++17、Python 3（pybind11）。
- **Gateway 能力**：相机（Camera2 / NdkCamera）、USB 串口（usb-serial-for-android，MIT → PTY）、UVC 摄像头（libuvc）、传感器 / 定位、网络与蓝牙状态、通知、剪贴板。

### 3.6 AI 栈

- Linux 侧原生：ONNX Runtime、PyTorch（CPU）、llama.cpp（自带 OpenAI 兼容服务）。
- Android 侧推理代理（Gateway 内）：Qualcomm QNN / SNPE（需高通 SDK 许可）、NNAPI（其他芯片）。厂商库是 bionic 链接的，只能在 Android 侧加载；Linux 经 gRPC + 共享内存调用。
- 统一 API：`tortix.inference.AutoModel(...)`，CPU 后端在 Linux 进程内，NPU / GPU 后端走代理。

### 3.7 存储与更新

- `/home/<user>` 放 App 私有目录，升级不动；rootfs 由 apt 正常读写。
- targetSdk 28 保留传统存储模型：授权后 `/sdcard` 全量可读写；U 盘在 `/storage/XXXX-XXXX` 下绑定进 `/media`。
- 更新：rootfs 镜像 `tar.zst` + SHA256 + manifest；增量用 `zstd --patch-from` 二进制补丁；"恢复出厂"= 重解压基础镜像，保留 `/home`。

### 3.8 构建与分发

- **rootfs**：Docker（Apple Silicon 原生 arm64）里跑 `mmdebstrap`，一条流水线产出 Debian 13 的 base / desktop / dev 三档。
- **native**：NDK r27+ / CMake；Rust 用 cargo-ndk（Android 目标）和 Docker 交叉编译（Linux arm64 gnu 目标）。
- **CI**：GitHub Actions（`ubuntu-24.04-arm` 原生 arm64 runner）；设备测试用 3 台真机经 adb 跑冒烟与截图对比。
- **分发**：自有站点 / GitHub Releases。两种包：精简 APK（首次下载镜像）与离线完整 APK（APK 体积受 ZIP 格式限制，约 2GB 量级【待测】）；支持导入已下载的镜像文件。

---

## 4. 首次使用流程（目标体验）

1. 安装 APK（含伴生的 Termux:X11，一键安装）。
2. 选择镜像档位 → 下载 / 导入 → 解压（1~3 分钟）→ 创建用户与密码。
3. 三项可选设置：设为默认桌面；解除进程限制；平板"专用模式"（开机直进 Linux）。
4. 进入 Xfce 桌面。屏幕边缘滑出快捷菜单：回到 Android、键盘、设置、关机。

---

## 5. 幻影进程限制的处理

命令（需要 adb shell 权限）：

```
device_config set_sync_disabled_for_tests persistent
device_config put activity_manager max_phantom_process_count 2147483647
settings put global settings_enable_monitor_phantom_procs false
```

实现方式：Android 11+ 走无线调试让 App 自己连本机 adbd，或支持 Shizuku；低版本引导用户用电脑 adb。只改进程限制相关项，不动 SELinux。

---

## 6. 测试设备建议

| 定位 | 配置 | 说明 |
|---|---|---|
| 主力平板 | 骁龙 8 Gen 2/3 或 8 Elite，12~16GB，256GB+，Android 14~16 | Adreno 740 / 750 / 830，GPU 加速最有希望；配键盘盖，USB-C DP 输出 |
| 主力手机 | 同代骁龙，Android 13~16 | 验证小屏 HiDPI 与触控 |
| 国产 ROM 样本 | 澎湃OS / 鸿蒙 4 / ColorOS 各一台 | 后台管控与自启适配 |
| 低配样本 | 6~8GB 内存，Android 11~12 | 验证下限 |

---

## 7. 性能预期（proot，待 M0 实测校准）

| 场景 | 预期 |
|---|---|
| CPU 密集（推理、编译、压缩） | 接近原生 |
| 图形应用启动 | 比原生慢 30%~80% |
| 文件 IO 密集（apt / pip 安装、大量小文件） | 慢 1.5~3 倍 |
| Xfce 桌面操作 | 流畅（渲染在 Android 侧 X server 进程，不在 proot 内） |

---

## 8. 许可证清单

| 组件 | 许可证 | 使用方式 |
|---|---|---|
| proot（Termux 分支） | GPLv2 | 独立进程，随 APK 分发并附源码 |
| Termux:X11 | GPLv3 | 独立伴生 App，不链接其代码；若要单 App 内嵌，需整体 GPLv3 兼容或自研 |
| PulseAudio | LGPL | 动态链接 |
| Xvfb / virglrenderer / Mesa | MIT | 自研显示路线可自由使用 |
| usb-serial-for-android | MIT | Gateway |
| xterm.js | MIT | 恢复终端 |
| gRPC / protobuf | Apache-2.0 | IPC |
| Debian 软件包 | 各自许可证 | 随镜像分发；再发行需遵守 Debian 商标政策 |

---

## 9. 两个留给你定的点（不阻塞启动）

1. **开源还是闭源**：闭源 → Termux:X11 保持伴生 App 形态，中期自研 MIT 显示层；开源且 GPLv3 兼容 → 可直接内嵌成单 App。
2. **发行渠道**：默认自有渠道直装。若必须进应用商店，targetSdk 28 可能不满足部分商店要求，要另评估"原生库目录引导"的高成本路线。

---

## 实现状态（2026-12-31）

第 0 节的选型已经落地为可构建的代码，见仓库根目录的 `README.md`。与选型表相比的实际差异：

| 项 | 选型表 | 实际实现 |
|---|---|---|
| 运行时编排 | 自研 tortix-rt（Rust） | 在宿主 App 内用 Kotlin 实现（`TortixRuntime` / `ProotCommand`）：App 模式下 proot 由 `ProcessBuilder` 启动即可，Rust 留给 OS 模式需要系统调用级控制时再引入 |
| 用户态 init | tortix-init（Rust） | 已实现：`/etc/tortix/tortix.conf` + `services.d/*.toml`，退避重启，UDS 控制套接字，`tortixctl`；23 个单元测试 + macOS 端到端 + Debian 13 容器内实跑 |
| 音频 | PulseAudio 服务端在 Android 侧 | **未实现**。Linux 侧客户端和 `PULSE_SERVER` 路径已配置，Android 侧的 PulseAudio（module-sles）还没编进 App |
| Gateway / IPC SDK | Kotlin + C++ + gRPC + memfd | **未实现**，属于下一个里程碑 |
| 幻影进程处理 | 无线调试自动配置 | **未实现**，目前需 adb 手动执行（README 里有命令） |
| 平板专用模式（设备所有者） | kiosk | **未实现**；已实现"设为默认桌面 + 开机自启" |
| 显示 | Termux:X11 | 已实现；另加一种 **Web 桌面** 会话模式（Xvnc + websockify/noVNC 都在镜像里，浏览器访问 `http://127.0.0.1:6080/vnc.html`）。选型表里排除 VNC 是针对日常本机使用；作为远程 / 无显示端的入口它最省事，且不依赖任何伴生 App |
| 构建验证 | 真机矩阵 | 先在 Apple Silicon 上的 Android 14 arm64 模拟器跑通全链路（`scripts/emulator.sh`），真机矩阵仍是下一步 |

本机已验证：tortix-init 单元测试与容器内实跑、三档 Debian 13 镜像构建与冒烟测试、proot NDK 构建、APK 编译与 JVM 单元测试；Android 14 模拟器（SELinux enforcing）上从导入镜像到 Debian 桌面的全链路，见 README "已验证 / 未验证"。
**未在真机验证**（当时没有连接设备）：见 README "已验证 / 未验证"。

---

## 10. 下一步：真机验证清单

1. **机型矩阵**：Android 13 / 14 / 15 / 16 各一台，验证 targetSdk 28 测试 APK 从数据目录 exec；幻影进程限制实测；厂商后台限速实测。
2. **性能基线**：Termux 原生 vs proot Debian 13：`7z b`、`pip install torch`、`apt install xfce4`、Xfce 下终端 / 文件管理器 / Firefox 启动时间。
3. **单 App PoC**：我们的 APK（targetSdk 28）带 `libproot.so` 启动 Debian 13 + tortix-init + Xfce，Termux:X11 伴生显示；手机与平板各跑通一次开机到桌面。
4. **IPC 与音频 Demo**：Kotlin 写入 memfd 通道 → Linux 读取；Linux `paplay` 经 PulseAudio 模块出声。

---

## 11. 来源

- [Termux:X11 README](https://github.com/termux/termux-x11)（Android 7+、proot 需 `--shared-tmp`、chroot / unshare 需关闭 SELinux、后台限速说明、DPI 选项、GPLv3、Nightly Release 20261230）
- [termux/proot](https://github.com/termux/proot)（Termux 的 PRoot 分支，最近提交 2026-12-30）
- [termux-packages · pulseaudio](https://github.com/termux/termux-packages/tree/master/packages/pulseaudio)（`module-sles-sink` / `module-aaudio-sink`）
- [termux-app issue #1072](https://github.com/termux/termux-app/issues/1072)（targetSdk 28 与 exec 限制）
- [GrapheneOS：Termux on Android 16](https://discuss.grapheneos.org/d/23971-termux-wont-work-after-updating-to-android-16)、[termux-app issue #4434](https://github.com/termux/termux-app/issues/4434)、[issue #5160](https://github.com/termux/termux-app/issues/5160)（Android 16 兼容性）
- [Reddit：Might Termux stop working in the future due to Android API requirements?](https://www.reddit.com/r/termux/comments/1im2gzz/might_termux_stop_working_in_the_future_due_to)
- [ExTV/Podroid](https://github.com/ExTV/Podroid)（QEMU / pKVM 虚拟机路线，GPLv2）
- [ExTV/Podroid README](https://github.com/ExTV/Podroid/blob/main/README.md)
