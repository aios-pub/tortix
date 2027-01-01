# tortix 设计方案（Design）

> 状态速览（2027-01-01）：M0 技术验证已完成——在 Android 14 arm64 模拟器（SELinux
> enforcing）上，targetSdk 28 的 App 经 proot 启动 Debian 13 + Xfce（W^X 例外成立）；
> "Web 桌面"（Xvnc + noVNC，浏览器远程访问）与 SSH 编程链路已全链路跑通。
> 真机矩阵与 Termux:X11 显示链路是 M0 的剩余项，见 [README](../README.md) "已验证 / 未验证"。

本文记录 tortix 的目标、架构、关键决策、路线图与风险，供贡献者建立共同上下文。
日常构建与使用说明见 [README](../README.md)，选型依据与许可证见 [TECH_STACK.md](TECH_STACK.md)。

---

## 1. 目标与原则

- **把手机 / 平板当成一台独立的 Linux 设备**：开机进 Linux 桌面，Android 尽量不可见；
  同时保留从浏览器远程访问的能力。
- **无 root，普通 App 权限**：不在没有底包控制权的设备上要求任何特权。
- **Linux 侧保持干净的标准 Debian**：不魔改包管理，所有自研组件（tortix-init 等）以
  deb 形式装进用户态，随时可以用官方包替换。
- **同一套代码覆盖两种交付形态**：
  - **App 模式**：任意 Android 9+ 机型，侧载 APK 即用；
  - **OS 模式**（远期）：定制 Android 底包 + 平台签名 + 预装，特权放开后可切换到
    namespace 容器获得接近原生的性能。
- **开源友好**：自研代码 AGPL-3.0（把改版当网络服务提供也必须开放修改后的源码）；随附的第三方组件以独立进程 / 独立包形式分发，
  许可证边界清晰（见 [TECH_STACK.md](TECH_STACK.md) 第 8 节与 `THIRD-PARTY-NOTICES.md`）。

## 2. 总体架构

```
+--------------------------- 同一个 Linux 内核（Android 自带）---------------------------+
|  Android 用户态                               Linux 用户态（Debian 13 arm64）         |
|  宿主 App（Kotlin/Compose）                   tortix-init（PID 1，服务管理）          |
|   ├─ 前台服务：proot 启动 / 停止               ├─ Xfce 桌面（DISPLAY=:0 或 Xvnc :1）  |
|   ├─ 镜像安装 / 下载（tar.zst + SHA256）       ├─ sshd（2222）/ tortixctl             |
|   ├─ Termux:X11 显示端（本机桌面，可选）        └─ rsync/apt 等标准 Debian 工具        |
|   └─ Web 桌面入口（noVNC :6080，浏览器访问）                                          |
+--------------------------------------------------------------------------------------+
      proot（Termux 分支，NDK 静态编译为 libproot.so）负责路径重写与伪 root
```

- **运行时 = proot**：SELinux enforcing 下普通 App 无法挂载，namespace 容器在通用机型
  上不可用；proot（ptrace 系统调用拦截）是唯一零配置路线。损耗特征：CPU 密集接近原生，
  系统调用 / IO 密集变慢（1.5~3 倍）。
- **两种显示出口**：
  - **本机桌面**：Termux:X11（GPLv3，独立伴生 App）作为 X server，触控 / 硬件键盘 /
    Android 输入法经它转发；
  - **Web 桌面**：Xvnc + websockify/noVNC 全部在镜像内，浏览器即客户端，无需伴生 App。
- **无 systemd**：Android 内核的 PID 1 是 Android init。用户态 init 是自研的
  tortix-init（Rust）：TOML 服务定义、退避重启、Unix socket 控制端（`tortixctl`）、
  `PR_SET_PDEATHSIG` 保证父进程死后不留孤儿。

## 3. 关键设计决策

| 决策 | 选择 | 理由（一句话） |
|---|---|---|
| 运行时 | proot（Termux 分支） | SELinux enforcing 下唯一零配置路线 |
| targetSdk = minSdk = 28 | Android W^X 例外 | targetSdk ≥ 29 禁止执行 App 数据目录里的程序，rootfs 上千个可执行文件必须能跑 |
| rootfs | Debian 13 (trixie) arm64，mmdebstrap 构建，base/desktop/dev 三档 | 原生 deb 生态、无发行版商标约束、Xfce 4.20 / Python 3.13 |
| 用户态 init | tortix-init（Rust） | 没有 systemd 可用；服务定义用 TOML，控制走 UDS |
| 本机显示 | Termux:X11 伴生 App | Android 上最成熟的 X server；GPLv3 独立进程，不链接其代码 |
| 远程 / 无显示端 | Web 桌面（Xvnc :1 + noVNC :6080，仅监听 localhost） | 不依赖伴生 App，浏览器即客户端；需暴露局域网时用 tigervncpasswd + listen 0.0.0.0 |
| 默认浏览器 | Chromium（Debian 官方包） | 与 Edge 同为 Blink 内核；微软官方无 arm64 Linux 版 Edge（已核实）。proot 下沙箱经 `/etc/chromium.d` 注入 `--no-sandbox` |
| SSH | openssh-server，端口 2222，开机自启 | App 真实 uid 无 CAP_NET_BIND_SERVICE，绑不了 22；2222 兼顾 `adb forward` 与局域网 |
| Rust 工具链 | dev 镜像内置 rustup（rsproxy.cn 镜像），`CARGO_TARGET_DIR` 统一收口 | 国内可达；构建产物不散落在项目目录 |
| 后续：AI / 外设 | Gateway（NDK C++）桥接相机 / USB / NPU；IPC 走 UDS + memfd 共享内存 | 见路线图 M2 |

## 4. 仓库结构（现状）

```
tortix/
├── docs/                  # 设计与技术栈文档（本文件、TECH_STACK.md）
├── rootfs/                # Debian 13 rootfs 构建：mmdebstrap 流水线、变体包清单、overlay
│   ├── build.sh           #   宿主入口（Docker arm64）
│   ├── internal/          #   容器侧构建 + chroot 定制脚本
│   ├── variants/          #   base / desktop / dev 包清单
│   └── overlay/           #   覆盖进镜像的 /etc 配置（tortix.conf、services.d、skel）
├── linux-userland/tortix-init/  # 用户态 init 与服务管理器（Rust），同一二进制兼作 tortixctl
├── runtime/proot/         # Termux 分支 proot 的 NDK 构建脚本（talloc 静态链接）
├── android/               # 宿主 App（Kotlin + Compose）：runtime/ install/ service/ ui/
├── packaging/             # deb 元数据与 man 页
├── scripts/               # smoke.sh（容器冒烟）、emulator.sh（一键模拟器）
├── dist/                  # 构建产物（gitignore）
└── .github/workflows/     # CI
```

扩展约定：新增能力优先做成 rootfs 里的 `services.d/*.toml` 服务或标准 Debian 包；
需要 Android 侧能力（相机 / USB / NPU）时等 Gateway 就绪后经其桥接，不要在 Linux 侧
直接依赖 bionic 库。

## 5. 路线图

> 里程碑按"能力"划分，不绑定人数与日历。

- **M0 技术验证（进行中，大部分已完成）**
  - ✅ proot + Debian 13 + Xfce 在 Android 14 模拟器（SELinux enforcing）跑通
  - ✅ Web 桌面（Xvnc + noVNC）与 SSH 编程链路（含 VS Code Remote-SSH 前提）
  - ✅ proot 语义下的边界全部实测：SELinux 硬链接禁止、端口绑定特权、.l2s 属主
  - ⬜ Termux:X11 本机桌面链路（含 Android 输入法转发中文）
  - ⬜ 真机矩阵（Android 9~16、各厂商 ROM 的后台管控与幻影进程）
  - ⬜ 性能基线（Termux 原生 vs proot：矩阵乘 / fork / 小文件 IO / 应用启动）
- **M1 MVP**：镜像增量更新（保留 /home）、幻影进程自动化（无线调试自配或 Shizuku）、
  Web 桌面自适应分辨率与剪贴板互通、发布渠道（正式签名 APK + 镜像托管）、CI 补齐。
- **M2 外设 + AI**：Gateway（相机 / USB / 音频 / NPU 的 Android 侧桥）、memfd 共享内存
  IPC、本地推理服务（ONNX Runtime / llama.cpp，NPU 经 Android 桥）。
- **M3 OS 模式**：定制底包（SELinux 白名单、预装、平台签名）、namespace 容器运行时、
  A/B OTA、GPIO/USB 直通。
- **M4 产品化**：安全加固、文档站、示例库、应用打包工具。

## 6. 风险与对策

| # | 风险 | 对策 |
|---|---|---|
| 1 | 运行时只有 proot 一条零配置路线，系统调用密集场景有损耗 | 已实测桌面可用；重 IO 放 Android 侧；OS 模式底包放开后切 namespace 容器 |
| 2 | W^X：targetSdk ≥ 29 禁止执行数据目录里的程序 | targetSdk 28（Termux 同款）；Android 14 模拟器已验证可行；真机矩阵继续覆盖 15/16 |
| 3 | 幻影进程限制（Android 12+ 默认全系统 32 个子进程） | adb 关闭（README 有命令）；M1 做自动化 |
| 4 | proot 下 IO 变慢 | 预编译与缓存；`CARGO_TARGET_DIR` 等统一到数据分区；重 IO 放 Android 侧 |
| 5 | 国产 ROM 后台管控与自启限制 | 前台服务 + 常驻通知；引导加白名单；逐 ROM 适配清单 |
| 6 | 高通 NPU 门槛（QNN/SNPE 许可与 SoC 绑定） | 先 ONNX Runtime / llama.cpp（CPU）；NPU 路径从 RK3588（RKNN）验证起，QNN 做成独立插件 |
| 7 | SELinux 禁止硬链接 / 绑定特权端口等边界 | 已实测并在实现中消化（安装器复制、sshd 用 2222）；新边界按"实测→消化→记录"处理 |
| 8 | 资源门槛：rootfs 2~3GB，AI 框架再占 2~5GB | 三档镜像按需安装；最低建议 8GB RAM / 64GB 存储 |

## 7. 许可证与合规要点

- 自研代码：AGPL-3.0（见根目录 `LICENSE`）。
- 随附第三方组件各自的许可证与源码获取方式见 `THIRD-PARTY-NOTICES.md`；其中
  proot（GPLv2）以独立进程随 APK 分发，需随附源码获取方式。
- 基于 Debian 的 rootfs 原样分发没有额外义务；深度改版再发行时注意 Debian 商标政策。
- 高通 QNN / SNPE、部分厂商 SDK 有各自的许可协议，接入前逐个确认。
- 第三方产品名与商标归各自所有者；本项目与任何同类商业产品无 affiliation。

## 8. 参考

- [Termux:X11](https://github.com/termux/termux-x11)（Android 侧 X server；proot 需
  `--shared-tmp`、后台限速说明、GPLv3）
- [termux/proot](https://github.com/termux/proot)（Termux 维护的 PRoot 分支）
- [Debian Wiki · chroot / proot 对比](https://wiki.debian.org/)
- [Chromium 文档](https://www.chromium.org/developers/)（沙箱与 user namespaces）
- [rsproxy.cn](https://rsproxy.cn)（rustup / crates.io 国内镜像，dev 镜像使用其教程配置）
- [noVNC](https://github.com/novnc/noVNC)（MPL-2.0）、[TigerVNC](https://github.com/TigerVNC/tigervnc)（GPLv2）
- [Android 文档 · App 沙箱与 W^X](https://developer.android.com/privacy-and-security/security-app-sandbox)
- 同类方案对照（思路参考，均非本项目的一部分）：Termux / proot-distro（无 root）、
  Waydroid（反向路线：Linux 宿主 + 容器里的 Android）、Android Virtualization Framework
  （官方虚拟机路线）。
