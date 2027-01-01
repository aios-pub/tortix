# Tortix

[English](README.md) | 简体中文

**Debian 13 GNU/Linux，以一个普通 Android 应用的形式运行在手机和平板上，无需 root。**
开机进 Xfce 桌面，Android 尽量不可见 —— 把平板当成一台 Linux 设备用。
桌面可以显示在设备屏幕上（Termux:X11），也可以开在 Linux 内部的 Xvnc 里、用任意浏览器远程打开（Web 桌面）。

自研的开源项目（AGPL-3.0）：proot 运行时、用户态 init、宿主 App、镜像构建流水线全部自研；
第三方组件（Termux:X11、proot、Chromium 等）以独立进程或标准包形式使用，许可证见
[`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md)。

设计文档在 [`docs/PLAN.md`](docs/PLAN.md)（目标 / 架构 / 路线图）和 [`docs/TECH_STACK.md`](docs/TECH_STACK.md)（选型与许可证）。

## 它怎么工作

```
Android（宿主，SELinux enforcing，普通 App 权限）
└─ 我们的 App（targetSdk 28）
   ├─ Kotlin 宿主：安装镜像、启动、停止、日志、显示方式
   ├─ XServerLauncher ──app_process──▶ Termux:X11 的 X server（跑在本 App 进程内，socket 在共享的 /tmp）   ← 本机桌面
   ├─ proot（Termux 分支，静态链接 talloc，只依赖 bionic）
   │   └─ Debian 13 rootfs（flat tar.zst，App 私有目录）
   │       └─ tortix-init（Rust）：代替 systemd，启动服务、拉起 Xfce、提供 tortixctl
   │           ├─ 显示方式 = 本机桌面：Xfce 跑在 DISPLAY=:0（Termux:X11）
   │           └─ 显示方式 = Web 桌面：Xvnc :1 + websockify/noVNC :6080，Xfce 跑在 DISPLAY=:1     ← 浏览器
   └─ PulseAudio 服务端（Android 侧）◀── Linux 侧只有客户端，PULSE_SERVER 指向共享的 /run/tortix
```

几个决定性的选择（详见 `docs/TECH_STACK.md`）：

- **proot**：SELinux enforcing 下普通 App 不能挂载，namespace 容器在通用机型上走不通，proot 是唯一零配置路线。
- **targetSdk 28**：更高的 targetSdk 不允许执行 App 数据目录里的程序，rootfs 里的上千个可执行文件就跑不起来（Termux 同款做法）。
- **Termux:X11**（GPLv3）只做显示端，经标准 X11 socket 连接，不链接其代码。
- **Web 桌面**不需要任何显示端：Xvnc、websockify、noVNC 都在 Debian 镜像里，经 HTTP + WebSocket 访问。

## 三种显示方式

App 的"设置 → 显示方式"里选择，下次启动生效（宿主通过 `TORTIX_SESSION` 传给 tortix-init，优先于镜像里的 `/etc/tortix/tortix.conf`）：

| 方式 | 需要安装 | 用法 |
|---|---|---|
| **本机桌面** | Termux:X11 | 桌面直接显示在手机 / 平板屏幕上，触控、键盘、手写笔由 Termux:X11 处理 |
| **Web 桌面** | 无 | 桌面跑在 Linux 内部的 Xvnc（`:1`，仅监听本机）里，浏览器打开 noVNC 页面操作；适合远程访问、没有 X server 的环境、从电脑上用平板的 Linux |
| **仅服务** | 无 | 不启动桌面，只跑服务（sshd 等），`tortixctl` 管理 |

Web 桌面的访问地址是 `http://127.0.0.1:6080/vnc.html`（加 `?autoconnect=true&resize=remote` 可自动连接；Xvnc 和 websockify 都只监听用户态内部的 localhost，而用户态与 Android 共享网络命名空间，所以地址在设备和电脑上相同）。页面是专为手机优化的触摸客户端：轻点 = 左键单击，拖动 = 按住拖拽，长按 = 右键，双指滑动 = 滚轮；旋转屏幕时桌面会自动重排（远程 resize；`resize=scale` 则保持服务器几何尺寸仅等比缩放）。键盘按钮可把输入转发给远端（不支持输入法组合）。经典完整版 noVNC 页面仍在 `/full/vnc.html`：

- **设备上的浏览器**：直接打开上面的地址，或点 App 里的"在浏览器中打开"。
- **电脑上的浏览器**：`adb forward tcp:6080 tcp:6080`，然后打开同一地址。
- **局域网直连**：把镜像里 `/etc/tortix/tortix.conf` 的 `[web] listen` 改成 `"0.0.0.0"`，用 `tigervncpasswd /etc/tortix/vnc.pass` 设密码后重启，再用 `http://<设备 IP>:6080/vnc.html` 访问。没有密码文件时不要监听 0.0.0.0 —— 桌面就完全暴露了。

`[web]` 还可以改 `geometry`（默认 1280x800）、`port`、`display`。`tortixctl status` 里能看到内置服务 `xvnc` 与 `webvnc` 的状态，日志在 `/var/log/tortix/xvnc.log`、`webvnc.log`。

## 在本机（Mac）上用模拟器运行

不用真机就能把整个链路跑起来，并从 Mac 的浏览器操作 Debian 桌面：

```sh
make apk images                                  # 或用已有的 dist/ 产物
sdkmanager "emulator" "platform-tools" "system-images;android-34;google_apis;arm64-v8a"
scripts/emulator.sh --open                       # 创建 AVD、启动模拟器、安装 APK 与镜像、打开浏览器
```

脚本做的事：创建 `tortix` AVD（Pixel Tablet 配置，4 GB 内存，16 GB 数据分区）→ 启动模拟器并等待开机 → 以 root 关闭幻影进程限制 → 安装 APK、授予存储权限、推送镜像 → 以 Web 模式启动 App（经 `am start --es image_path … --es session web` 自动导入镜像）→ `adb forward tcp:6080` → 等到 noVNC 页面返回 200 → 打开浏览器。
再次运行只需 `scripts/emulator.sh --no-install --open`（镜像已装好）。

## 仓库结构

| 目录 | 内容 |
|---|---|
| `rootfs/` | Debian 13 arm64 镜像构建：`build.sh` → Docker 内 mmdebstrap → chroot 内定制；`variants/` 三档包清单，`overlay/` 直接覆盖进镜像的 `/etc` 等文件 |
| `linux-userland/tortix-init/` | 用户态 init 与服务管理器（Rust）。同一二进制兼作 `tortixctl`。`build.sh` 在 Debian 13 容器里编译并打成 deb |
| `runtime/proot/` | 用 NDK 构建 Termux 分支的 proot：固定版本 + SHA256 校验，talloc 用极简替身头文件静态编入 |
| `android/` | 宿主 App（Kotlin + Compose）。`runtime/` 启动参数与进程管理，`install/` 镜像安装与下载，`service/` 前台服务 |
| `packaging/` | deb 元数据与 man 页 |
| `scripts/` | `smoke.sh`：在 arm64 容器里解压镜像、chroot 进去实际运行 tortix-init；`emulator.sh`：在 Android 模拟器里跑起 App 与 Web 桌面 |
| `docs/` | 方案与技术栈 |

## 环境

- Apple Silicon Mac（arm64 容器原生运行，不需要 qemu）
- Docker Desktop（需要能拉到 `debian:trixie`；国内可配镜像加速）
- Android SDK：`platforms;android-36`、`build-tools`、`ndk;27.x`，默认路径 `~/Android/Sdk`
- JDK 17：`make jdk` 会下载到 `.tooling/`，不动系统 Java
- Rust 工具链（本机跑单元测试用）

## 构建

```sh
make init      # tortix-init → dist/deb/tortix-init_0.1.0_arm64.deb
make proot     # proot + loader → android/app/src/main/jniLibs/arm64-v8a/
make images    # base / desktop / dev 三档镜像 → dist/*.tar.zst
make apk       # → android/app/build/outputs/apk/debug/app-debug.apk（含 JVM 单元测试）
make test      # tortix-init 单元测试（本机）
make smoke     # 在容器里验证 desktop 镜像：解压、chroot、跑一遍 tortix-init
make dist      # 汇总到 dist/ 并生成 SHA256SUMS
```

`make rootfs VARIANT=base` 可单独构建一档；`MIRROR=https://mirrors.ustc.edu.cn/debian make images` 使用国内镜像（`make init` 同样接受 `MIRROR`；deb.debian.org 在国内可能只有 100 KB/s）。

镜像三档（已构建，解压后体积）：

| 档位 | 内容 | 压缩 | 解压 |
|---|---|---|---|
| base | 命令行 Debian 13，git / ssh 客户端 / 常用工具 | 83 MB | 376 MB |
| desktop | base + Xfce 4.20 + Fcitx5 中文输入 + Onboard 触屏键盘 + **Chromium（默认浏览器，开发者日常）** + Firefox ESR（备用）+ Noto CJK 字体 + Web 桌面（Xvnc / noVNC / websockify） | 790 MB | 2.1 GB |
| dev | desktop + gcc / clang / gdb / cmake / Python 3 / pip / venv / openssh-server + **Rust（rustup，rsproxy.cn 镜像）** | 1.0 GB | 约 3.2 GB |

## 装到设备上

1. 设备要求：arm64，Android 9+（minSdk 28），建议 8 GB 以上内存、Android 11~16。
2. 显示方式为"本机桌面"时需要显示端，Web 桌面和仅服务模式不需要：
   - `dist/tortix-0.1.0.apk`
   - [Termux:X11](https://github.com/termux/termux-x11/releases/tag/nightly) 的 `termux-x11-default-release.apk`（仅本机桌面）
3. 把镜像传到设备（例如 `adb push dist/tortix-debian13-desktop-arm64-0.1.0.tar.zst /sdcard/Download/`），或者在 App 里填下载地址。
4. 打开 tortix → "选择镜像文件" → 等待解压（约 2 GB，几十秒到几分钟）→ 自动启动。
5. 本机桌面：点"打开桌面"。Web 桌面：设置里把显示方式切到"Web 桌面"后启动，点"在浏览器中打开"，或在电脑上 `adb forward tcp:6080 tcp:6080` 后访问 `http://127.0.0.1:6080/vnc.html`。
6. **编程输入（推荐顺序）**：
   - **SSH 终端（首选，输入体验与本地一致）**：dev 镜像开机自动启动 sshd（端口 **2222**，22 需要内核特权，App 无权绑定）。配好密钥后：电脑上 `adb forward tcp:2222 tcp:2222 && ssh -p 2222 root@127.0.0.1`；同一局域网则直接 `ssh -p 2222 root@<手机IP>`。密钥：把你的公钥追加进用户态的 `~/.ssh/authorized_keys`（可用 `adb shell` 直接写入，注意属主要改成 App 的 uid），或在桌面终端里 `passwd` 后用密码登录。**VS Code Remote-SSH** 直接可用：登录 shell 里 rustc / cargo / git 环境齐全，`CARGO_TARGET_DIR` 已生效。
   - **浏览器 Web 桌面**：日常够用。实测普通字符、Enter、空格正常；中文输入建议用桌面里的 Fcitx5（Ctrl+Space 切换后打拼音，由 Linux 侧组词）或直接走 SSH（Mac 输入法在终端里完美工作）。
   - **本机桌面（Termux:X11 + 硬件键盘）**：待真机验证。
7. 可选：设置里打开"开机自动启动"，并在系统设置里把 tortix 设为默认桌面，即可开机直进 Linux。
8. 幻影进程限制（Android 12+ 默认限制 App 子进程 32 个）：**实测 Tortix 的前台服务可保护进程不被查杀，一般无需任何操作**；如在部分厂商 ROM 上仍遇启动失败，可执行一次
   ```sh
   adb shell device_config set_sync_disabled_for_tests persistent
   adb shell device_config put activity_manager max_phantom_process_count 2147483647
   adb shell settings put global settings_enable_monitor_phantom_procs false
   ```

进到桌面后：`tortixctl status` 查看服务，`tortixctl start sshd` 开 SSH（dev 镜像），`/etc/tortix/rc.local` 放开机自启脚本，`/etc/tortix/services.d/*.toml` 定义服务。`man tortix-init` 有完整说明。

### 浏览器（开发者日常使用）

默认浏览器为 **Chromium**，与 Microsoft Edge 同为 Blink 内核：Chrome 商店扩展、DevTools 完全一致。选它而不是 Edge 的原因：**微软官方没有 arm64 Linux 版 Edge**——官方 apt 源的 Release 声明了 arm64，实际只有 amd64 包（已核实 `packages.microsoft.com/repos/edge`）。Firefox ESR 保留为备用。已烘焙的预配置：

- `--no-sandbox --no-first-run` 经 Debian 官方机制 `/etc/chromium.d/tortix-proot.sh` 注入——Chromium 沙箱依赖 user namespaces，proot 下不存在，不加浏览器起不来
- 系统默认浏览器指向 Chromium（update-alternatives + `/etc/xdg/mimeapps.list`）
- 版本随构建钉死（当前 156.0.8078.159），设备上 `apt upgrade` 跟进上游

**关于 NPU 加速（如实说明）**：浏览器侧目前做不到——Edge 的 NPU 功能（Copilot、Studio Effects）是 Windows 独占；Chromium 的 WebNN 在 Linux 只有 CPU 后端；手机 NPU（QNN / NNAPI）只能从 Android 侧进程调用，浏览器进程够不到。规划中的 **Gateway AI 桥**（M2）会让 Linux 侧应用经 Android 调 NPU，并以本地 API（如 llama.cpp 的 OpenAI 兼容服务）暴露给 Web 应用；浏览器渲染本身的加速上限目前是 llvmpipe 软渲染（Adreno 机型的 Turnip/Zink 在后续里程碑）。

### Rust（dev 镜像内置）

dev 镜像按 [rsproxy.cn](https://rsproxy.cn) 的 getStarted 教程安装 rustup，并系统级化以适配单用户布局：工具链在 `/usr/local/rustup` + `/usr/local/cargo`，`/usr/local/bin` 放 `rustup` / `rustc` / `cargo` 代理。镜像源按教程烘焙进环境（`RUSTUP_DIST_SERVER` / `RUSTUP_UPDATE_ROOT` 写入 `/etc/profile.d/00-rust.sh` 和 tortix 的 `[env]`），`$CARGO_HOME/config.toml` 配置教程原文的 `rsproxy-sparse` crates 源：

```sh
rustc --version && cargo --version   # 构建时钉死的 stable；构建容器内已验证 hello world 编译 + serde 经 rsproxy 拉取
rustup update                        # 在设备上跟进最新 stable，同样走 rsproxy
cargo add serde && cargo build       # crates.io 经 rsproxy-sparse
```

编译产物统一收口：`CARGO_TARGET_DIR=/usr/local/cargo/target` 已写进镜像环境（profile.d 与 tortix `[env]`），任何目录下的项目编译都落在 App 私有数据分区（快），`/sdcard` 上的项目也不会在项目目录里生成 `target/`。单个项目想改回就地输出，在项目里建 `.cargo/config.toml` 写 `build.target-dir` 即可。

以上在模拟器上已实测：登录 shell 里 `CARGO_TARGET_DIR` 生效，hello world 离线编译通过且项目目录无 `target/`，`serde_json` 经 rsproxy 拉取 + 编译全程 6 秒，二进制产物落在 `/usr/local/cargo/target/debug/`。

## 已验证 / 未验证

**已在本机验证：**

- tortix-init：26 个单元测试（配置解析、`TORTIX_SESSION` 覆盖、依赖顺序、退避重启、控制套接字、优雅停止、两种桌面会话的 X 等待包装与端口推导）；macOS 上进程级端到端运行；在 Debian 13 arm64 容器中用 Debian 自带 rustc 编译并打成 deb（Linux 专有的 `prctl` 代码只在这个构建里编译）。
- 三档镜像：构建成功；desktop 镜像的 `make smoke` 通过 —— 容器内解压、chroot，tortix-init 完成一次真实的无界面启动（服务、自启脚本、`tortixctl ping/status/restart/shutdown`、干净退出），**再以 Web 模式启动一次**：Xvnc `:1` 与 websockify 只监听 localhost，`GET /vnc.html` 返回 200，xfce4-panel / xfwm4 / xfdesktop 都在 `:1` 上，VNC 握手（`RFB 003.008`）成功，`tortixctl status/shutdown` 正常，退出码 0。
- proot：NDK 27 编译通过，只依赖 `libc.so` / `libdl.so`；loader 为纯静态 ELF。
- App：`assembleDebug` 通过；10 个 JVM 单元测试通过（proot 参数与 `-v` 取值、环境变量、locale / hostname / DNS / DPI 推导）。
- **Android 14 模拟器全链路**（Pixel Tablet 配置的 AVD，API 34 google_apis arm64，SELinux enforcing，App 落在 `untrusted_app_27` 域）：`scripts/emulator.sh` 一条命令完成安装 APK → 推送镜像 → App 导入镜像（复制 + SHA-256 校验 + 解压 1.7 GB，约 15 秒）→ 自动以 Web 模式启动 → `adb forward` → noVNC 页面返回 200，全程约 20 秒；在 Mac 的浏览器里看到完整 Xfce 桌面，鼠标点击、键盘输入、打开 Thunar 与终端、执行 `cat /etc/tortix-release; uname -a; tortixctl status`（内核显示为 `6.1.23-android14`）都正常；App 里"停止" → `tortixctl shutdown` → D-Bus / Xfce / Xvnc 整棵进程树 1 秒内干净退出。
- 模拟器上抓到并修复了五个只有真机才会暴露的问题：SELinux 禁止 App 创建硬链接（Android 11+，`avc: denied { link }`，安装器改为复制）；Termux 分支的 proot 要求 `-v <整数>`；`dbus-launch` 在 X server 尚未就绪时会杀掉 D-Bus（会话改为等 `xdpyinfo` 握手成功后再启动，冷缓存下 3/3 次成功，旧逻辑 2/3 次失败）；App 侧 `LocalSocket` 连接控制套接字从来没成功过（默认是抽象命名空间、且 `setSoTimeout` 不能在 connect 之前调用），所以之前"停止"只能靠强杀；强杀 proot 会留下孤儿进程（proot 被杀后来不及清理）—— 现在：优雅关闭为第一选择，超时则按 /proc 进程树整棵杀掉，tortix-init 及其服务都设置了 `PR_SET_PDEATHSIG`，下次启动前再清扫一次残留。

**尚未在真机验证**（模拟器不能替代的部分，这是下一步）：

- 本机桌面模式整条链路：`app_process` 拉起 Termux:X11 并完成握手、X11 socket 经共享 `/tmp` 对 proot 内可见、触控 / 键盘 / DPI。模拟器上没有装 Termux:X11，只验证了 Web 桌面。
- 各 Android 版本与各 ROM：targetSdk 28 执行 rootfs 内程序在 Android 9–16 真机上的表现（Android 14 模拟器上已确认可行）；厂商后台限速、幻影进程限制的实际表现（模拟器上需用 adb 关闭）。
- 真机上 zstd-jni 解压 1.7 GB 镜像的耗时与内存峰值；Web 桌面在真机浏览器和局域网内的延迟。
- 音频（Android 侧 PulseAudio 尚未实现）。

## 已知限制

- 没有 systemd、FUSE、特权：snap / flatpak / docker / sshfs 不可用；浏览器要 `--no-sandbox`。
- 整个用户态以单一"伪 root"身份运行（proot `--root-id`），root 的家目录是 `/home/tortix`。
- Android 11+ 的 SELinux 不允许任何 untrusted app 创建硬链接：安装器在 proot 之外解压，镜像里的硬链接（`perl5.40.1`、`perlthanks`、`zipinfo` 等 3 个）被复制成普通文件。用户态内部没有这个问题，proot 的 `--link2symlink` 会把 `link()` 模拟成符号链接，apt / dpkg 正常工作。
- 镜像里保留了 mmdebstrap 创建的 8 个设备节点，安装器会跳过（App 无权创建），运行时绑定 Android 的 `/dev`。
- GPU 加速未配置，默认 llvmpipe 软件渲染；Web 桌面是 Xvnc 软件渲染 + VNC 编码，适合远程操作，不如本机桌面流畅。
- 仅 arm64。

## 许可证

自研代码以 [GNU AGPL-3.0](LICENSE) 发布（根目录 `LICENSE`）。除常规 copyleft 条款外，AGPL 的网络服务条款意味着：任何人把修改后的 Tortix 作为网络服务提供时，也必须向服务用户开放修改后的源码。随附与安装的第三方组件的许可证与源码获取方式见 [`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md) 和 [`docs/TECH_STACK.md`](docs/TECH_STACK.md) 第 8 节：proot（GPL-2.0）以独立进程随 APK 分发并附源码获取方式；Termux:X11（GPL-3.0）为用户单独安装的独立应用，不链接；rootfs 内组件为 Debian 标准包，各自许可证随包分发。
