# Agents.md — tortix 项目开发指南（AI Agent / 新成员必读）

> 本文件记录开发过程中踩过的坑和教训。每条都是实测验证过的结论，不是猜测。
> 按子系统分组，新条目追加到对应小节末尾。

## 目录

- [Android / SELinux](#android--selinux)
- [proot（Termux 分支）](#proot-termux-分支)
- [D-Bus / 桌面会话](#dbus--桌面会话)
- [Android LocalSocket](#android-localsocket)
- [RFB / VNC 客户端（App 内显示）](#rfb--vnc-客户端app-内显示)
- [幻影进程限制](#幻影进程限制)
- [CI/CD（GitHub Actions arm64）](#cicd-github-actions-arm64)
- [镜像 / 网络可靠性](#镜像--网络可靠性)
- [Shell / 脚本转义](#shell--脚本转义)
- [Kotlin / Gradle / AGP](#kotlin--gradle--agp)
- [通用原则](#通用原则)

---

## Android / SELinux

- **Android 11+ SELinux 禁止 untrusted app 创建硬链接**（`avc: denied { link }`）。
  App 侧解压 tar 遇到硬链接条目时必须改为复制文件；proot 内部用 `--link2symlink`
  模拟则不受影响。
- **绑定 1024 以下端口需要 `CAP_NET_BIND_SERVICE`**，普通 App 没有。sshd 用 2222，
  websockify 用 6080。
- **App 无权创建设备节点**。安装器跳过镜像中的设备节点，运行时绑定 Android 的 `/dev`。
- **App 数据目录可执行**仅当 targetSdk ≤ 28（W^X 例外）。targetSdk ≥ 29 会禁止执行，
  rootfs 里所有二进制都无法运行。这是项目能用 targetSdk 28 的唯一原因。

## proot（Termux 分支）

- **`-v` 需要整数参数**（`-v 1`），不接受重复 `-v -v`（上游 proot 接受，Termux 分支不接受）。
- **`--link2symlink` 会把 `link()` 变成指向 `.l2s.*` 备份文件的符号链接**。这些备份文件
  的属主必须与运行 proot 的 uid 一致，否则后续访问会 EACCES。
- **绝不要混用 adb root 会话和 app uid 会话操作同一 rootfs**。adb root 创建的文件属主是
  root（真实 uid 0），app 进程（真实 uid 10192）无法读写，导致 EACCES → proot 显示为
  符号链接不可读 → 执行编译产物报 rc=126。如必须用 adb root 调试，操作完 `chown -R`
  回 App uid。
- **proot 的 `--kill-on-exit` 只在 proot 本身能运行代码时有效**。如果 Android 杀掉了
  proot 进程（SIGKILL），tracee 进程树不会清理，会留下孤儿。App 侧需要
  `UserlandProcesses` 按 /proc 进程树整棵清理，且用户态 init/服务需设置
  `PR_SET_PDEATHSIG`。
- **NDK 交叉编译 proot 时，`HOST_TAG` 必须用 `ls` 探测实际存在的 prebuilt 目录**
  （`darwin-x86_64` / `linux-x86_64` / `linux-arm64`），不要根据 `uname -s` 猜——
  NDK 27.2 在 Linux ARM64 主机上只提供 x86_64 工具链。

## D-Bus / 桌面会话

- **`dbus-launch --exit-with-session` 会把自己的 X 连接绑定到 D-Bus 生命周期**。
  如果 X server 尚未就绪，dbus-launch 连不上 X → 直接杀掉消息总线 → 桌面报
  "Unable to contact settings server"，且错误输出被重定向到 /dev/null 看不到。
  修复：会话包装脚本等 `xdpyinfo` 握手成功后再启动（只检查 socket 文件存在不够——
  Xvnc 刚创建 socket 但尚未接受连接时会误判）。冷缓存下旧逻辑 2/3 次失败，
  新逻辑 3/3 次成功。
- **`DBUS_DEBUG_OUTPUT=1` 必须设置**，否则 dbus-launch 把 stderr 重定向到 /dev/null，
  D-Bus 挂了完全没有日志。

## Android LocalSocket

- **默认 namespace 是抽象命名空间**，不是文件系统。`LocalSocketAddress(path)` 不传
  `Namespace.FILESYSTEM` 时连接的是抽象 socket（永远 ECONNREFUSED），不是文件系统
  里的 Unix socket。strace 可看到 `sun_path=@"/path"`（@前缀 = 抽象）。
- **`setSoTimeout()` 必须在 `connect()` 之后调用**。connect 之前 socket fd 还不存在，
  调用会抛 "socket not created"。

## RFB / VNC 客户端（App 内显示）

- **SetPixelFormat 的 red/green/blue shift 各 1 字节 + 3 字节填充**（RFC 6143 §7.5.1；
  TigerVNC `common/rfb/PixelFormat.cxx` 的 `read()` 用 `readU8` 读三个 shift 后
  `skip(3)`）。写成 2 字节 short 会让服务端解出重叠的通道，`isSane()` 判定失败并以
  "Invalid pixel format" 断连——0.1.4 到 0.1.19 每个版本的 App 内显示都因此失败，
  中间还误判成"TigerVNC 不接受 16bpp"。**协议字段宽度必须对着服务端源码逐字核对**，
  不要凭记忆，更不要在没有真实服务端验证的情况下连发版本。
- **RFB 是请求驱动**：服务端每个 FramebufferUpdateRequest 只回一帧，客户端处理完一帧
  必须立刻发下一个 incremental 请求，否则首帧之后画面冻结。
- **Compose 不会因为 Bitmap 像素变化而重绘**：同一个 Bitmap 实例反复赋给 state 不会触发
  重组/重绘。用帧计数器 state 在 draw 阶段（`Canvas {}` 里）读取，只失效 draw。
- **回环 socket 用 `Socket(Proxy.NO_PROXY)`**：默认 `new Socket()` 走代理感知实现，在
  有系统代理/隧道（utun）的 Mac 上连 ::1 会"假成功"——connect 立刻返回、本地地址显示
  127.0.0.1、服务端根本没收到、随后读到 EOF。Python 原生 socket 同一端口一切正常。
- **ServerCutText 是服务端→客户端的消息类型 3**；6 是反方向的 ClientCutText。
- **协议层放纯 JVM 类（`RfbClient`），Android 侧只做 Bitmap 渲染（`VncClient`）**，
  这样 `RfbClientTest` 能用脚本化假服务端跑完整握手、更新循环和异常路径。测试里逐字
  移植了 TigerVNC 的 `PixelFormat::read()` + `isSane()`，直接校验线上字节。
- **Compose 的 `pointerInput` 协程跑在主线程**：在里面直接 `socket.write()` 会抛
  `NetworkOnMainThreadException`，被 `runCatching` 吞掉后表现为"画面正常但触摸/键盘
  全部无效"（0.1.4–0.1.19 都是如此）。输入必须进队列（`LinkedBlockingQueue`），由后台
  发送线程写 socket；读线程自己的 FramebufferUpdateRequest 可以直接写。
- **Xvnc geometry 别用 `displayMetrics`**：它不含系统栏和摄像头开孔（Android 14 平板
  模拟器上差 120px）。API 30+ 用 `WindowManager.maximumWindowMetrics` 的 bounds 并扣掉
  `displayCutout`，再扣掉查看器底栏（`VncClient.BAR_HEIGHT_DP`），桌面才能 1:1。
- **软键盘弹出时不要缩小桌面**：`imePadding()` 加在整个布局上会把桌面压成一小块。
  底栏用 `Modifier.align(BottomCenter).imePadding()` 上浮到键盘上方，桌面保持原尺寸。
- **模拟器上测触摸**：注入 `input tap` 前必须确认目标 App 在前台
  （`dumpsys window | grep mCurrentFocus`）——同一台模拟器上用户自己的 App 会抢前台，
  点击会落到别的 App 上，看起来像"事件被丢弃"。需要不受干扰的验证时，另起一个无窗口
  实例：`emulator -avd alinux -port 5558 -no-window`。截图原始像素坐标 = `input` 坐标，
  但 Read 工具展示的图片被缩放了（宽 2000），换算系数 = 原宽 / 2000。
- **Compose 里没有任何节点持焦点时，第一个按键会让第一个可聚焦控件获得焦点**。
  查看器里这就是"返回"按钮：外接键盘按回车 = 点了返回，直接退出桌面。键盘焦点必须
  明确交给桌面画布（`focusRequester` + `focusable()`，触摸时 `requestFocus()`），底栏
  按钮用 `focusProperties { canFocus = false }` 排除。物理键盘转发在 Compose 1.7.6 里
  `KeyEvent.nativeKeyEvent` 是成员属性（不是扩展函数）。
- **Xvnc 不会自己重复按住的键**：客户端必须把系统的重复 KeyDown（`repeatCount > 0`）
  也作为按键事件发过去，否则长按只出一个字符。
- **软键盘输入框不能"每敲一个字就清空"**：输入法的退格键没有东西可删，事件根本不会
  产生；组词中的输入法也会被重置而重复提交字母。要保留文本、按差值转发（删除 →
  Backspace，新增 → 字符），回车时清空。
- **Gboard 不理会 `TYPE_TEXT_FLAG_NO_SUGGESTIONS`**（仍给建议，提交时把 `la` 纠正成
  `ls`）；而且 Compose 1.7.6 只有在**非 `singleLine`** 的输入框上才会带这个标志。
  密码类输入框（`KeyboardType.Password`，`BasicTextField` 不遮盖文字）输入法才会放
  过；同时把视图设为 `IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS`，否则系统会
  弹"保存密码"。验证输入法到底收到了什么：`logcat | grep onStartInput(EditorInfo`。
- **模拟器上 `input tap` 点 Gboard 按键前先截图核对坐标**：建议条/密码模式会让键盘
  布局上下移动，凭记忆的坐标会点到别的键，看起来像"输入法乱改字母"。
- **横屏/沉浸式必须配 `android:configChanges`**（orientation|screenSize|screenLayout|
  smallestScreenSize|keyboardHidden），否则每次旋转都重建 Activity、重连 viewer。
- **模拟器端到端**：SDK 在 `~/Android/Sdk`，AVD `spike35`（Android 15，1080x2400@420，
  adb 可 root）。本地 `dist/alinux-*.tar.zst` 是改名前的镜像（里面是 `alinux-init`），
  App 会拒绝导入，要用发布版 `tortix-*.tar.zst`。

## 幻影进程限制

- **Android 12+ 默认全系统 32 个子进程上限**。桌面一开（Xvnc + Xfce + Fcitx5 +
  dbus ≈ 30+ 进程）必撞。
- **前台服务可保护进程不被查杀**（Android 14 模拟器实测：恢复默认限制 32 + 监控开启
  + App 退后台 + 前台服务运行，3 分钟后全部进程存活、零查杀日志）。Tortix 的
  前台服务已提供此保护。部分厂商 ROM 可能仍有限制——启动失败时才需要 adb 修复。
- **`PR_SET_PDEATHSIG` 必须在每个子进程自己设置**（fork 会清除）。tortix-init 的
  `service.rs` 在 spawn 时设置，确保父进程（proot 或 tortix-init）被 SIGKILL 后
  子进程自动终止。
- 用户态 init 还需要在启动前清扫上一次的残留进程（按 /proc 进程树匹配 argv[0]
  指向 rootfs 内不存在的路径 = 孤儿）。

## CI/CD（GitHub Actions arm64）

### Runner 选择

- **APK 构建用 `ubuntu-24.04`（x86_64）**：NDK 27.2 没有 arm64 Linux host 工具链，
  arm runner 上执行 x86_64 clang 报 exit 126。APK 是交叉编译到 arm64 Android 的，
  x86_64 host 完全没问题。
- **deb / rootfs 镜像构建用 `ubuntu-24.04-arm`**：mmdebstrap 和 chroot 需要原生 arm64
  （x86 下 qemu 模拟太慢）。arm runner 的 Docker 正常可用。
- **ARM runner 的 `/usr/local/lib/android` 不可写**。Android SDK 相关安装放
  `$HOME/android-sdk`，并通过 job 级 `env: ANDROID_HOME: /home/runner/android-sdk`
  让所有 step 共享。

### 环境变量传递链（最常踩的坑）

```
workflow env (RUSTUP_FETCH_MIRROR=...)
  → Makefile (MIRROR ?=)
    → rootfs/build.sh (docker run -e ...)
      → rootfs/internal/build.sh (customize hook env)
        → inside.sh (chroot 内)
```

**每一层都必须显式传递，任何断链 + `set -euo pipefail` = unbound variable 报错。**
修复方法：在 docker run 的 `-e` 列表和 customize hook 的 `env` 前缀中都加入变量。
安全默认值用 `${VAR:-fallback}` 放在各脚本顶部。

### NDK 安装

- `android-actions/setup-android@v3` 在 license 阶段可能失败（与 GitHub runner 版本
  有关）。替代方案：直接用 runner 预装的 `sdkmanager`（x86 runner 有；arm runner 没有
  ——需手动下载 cmdline-tools 并安装到 `$HOME/android-sdk`）。
- NDK 版本固定为 `27.2.12479018`。

### rsproxy.cn 可达性

- **rsproxy.cn 从 GitHub CI runner（美国）不可达或极慢**。dev 镜像构建时
  `RUSTUP_FETCH_MIRROR` 必须设为 `https://static.rust-lang.org`（官方源，CI 直连快）。
  镜像内烘焙的设备端源保持 rsproxy 不变（国内用户 `rustup update` 走国内）。
- inside.sh 已实现回退链：`RUSTUP_FETCH_MIRROR → rsproxy.cn → static.rust-lang.org`，
  每个带重试。

### `set -euo pipefail` 陷阱

- 构建脚本里 `${VAR}` 在 VAR 未定义时直接报错退出。所有可选环境变量用
  `${VAR:-default}`。
- 向 docker run 传 env 时，`-e VAR` 只传宿主的 VAR 值；如果宿主 VAR 未设置，
  容器内也收不到。确保在 workflow job env 或 Makefile 顶层显式赋值。

## 镜像 / 网络可靠性

- **deb.debian.org 从国内可能只有 100 KB/s**。使用 `MIRROR=` 传国内镜像
  （USTC / Aliyun / TUNA）。但这些镜像也可能间歇性不可用——构建脚本需带重试或回退。
- **所有镜像站可能同时降级**（2027-01-01 实测全部降到 KB/s 级）。构建脚本应支持
  镜像轮换重试。
- **rsproxy.cn 的 rustup-init.sh 下载要求 `$HOME` 与 `/etc/passwd` 中该 uid 的 home
  目录一致**，否则触发 sudo 保护报错拒绝运行。chroot 构建时显式设置 `HOME` 与
  passwd 匹配。
- **Maven Central 从 GitHub runner 可能间歇性不可达**。在 `settings.gradle.kts` 的
  `pluginManagement` 和 `dependencyResolutionManagement` 中把
  `https://maven-central.storage-download.googleapis.com/maven2/` 放在首位
  （与 dl.google.com 同网络，GitHub runner 直连可靠）。
- **static.rust-lang.org 没有 `/rustup-init.sh`（永久 404，官方入口是
  `https://sh.rustup.rs`）**，而 rsproxy.cn 有这个路径。镜像回退链按镜像选
  bootstrap URL，否则 CI 上 dev 镜像（唯一装 Rust 的变体）永远 404 官方源、
  只能赌 rsproxy 从 runner 可达（2027-01-02 实测：连续 3 次 dev 构建失败，
  base/desktop 因不装 Rust 全部成功；表现为 `curl: (22) 404` 后
  "all rustup mirrors failed"）。

## Shell / 脚本转义

- **嵌套 heredoc 引号在 zsh 中会破坏外层**。如果脚本内容包含 `EOF` 行，外层 heredoc
  会被提前截断。解决：先写脚本到文件，再执行文件。
- **Python 字符串字面量会吃 `\"`**。要用 Python 往 Kotlin/Java 写含转义引号的代码时，
  必须用 raw string `r"..."` 或双重转义 `\\\\"`。已踩坑：Python 写 Kotlin 的
  `Regex("\"browser...")` → Python 输出 `"browser`（`\"` 被解析为 `"`）→ Kotlin
  语法错误。修复：`r'...'`。
- **XML 字符串里 `&&` 必须写成 `&amp;&amp;`**。aapt2 严格解析 XML 实体引用。
- **`sed -i ''` 是 macOS 专用**，Linux 用 `sed -i`。跨平台编辑用 Python `pathlib`
  替代。
- **Makefile 里的 `MIRROR ?=`** 设置为空字符串后，target 里 `MIRROR="$(MIRROR)"`
  会传空值到子脚本。子脚本用 `${MIRROR:-default}` 回退 ✓。
- **shell 变量的值本身包含 `$` 时**（如 Android 设备路径里有 `$`），sed / python
  替换时需要额外转义。

## Kotlin / Gradle / AGP

- **AGP 8+ 默认 `buildFeatures.aidl = false`**。使用 AIDL 必须显式
  `buildFeatures { aidl = true }`。
- **`readLines()` 返回不可变 `List<String>`**。需要按索引赋值时用
  `readText().split("\n").toMutableList()`。
- **Kotlin `const val` 只能放在 `companion object` 或顶层**，类体中用 `private val`。
- **Kotlin 字符串 `\\s` = 一个反斜杠 + s**（正则 `\s`），`\\\\` = 两个反斜杠
  （正则 `\\`）。从 Python 写 Kotlin 字符串时注意双转义。
- **Kotlin `DataOutputStream.write(Byte)` 不存在**——用 `writeByte(Int)`。
- **`Image(...)` 在 Compose 里是函数调用**，modifier 里嵌 lambda 后别忘 `)` 关闭。
- **Shizuku api 13.1.5 的 `Shizuku.newProcess()` 是 private**。运行命令的方式：
  定义一个 `UserService`（AIDL 接口 + 实现），通过 `Shizuku.bindUserService()`
  把自己的代码加载进 Shizuku 服务进程（shell uid）执行。
- **AGP 8 的 AIDL 编译需要 `buildFeatures { aidl = true }`**，默认关闭。

---

## 通用原则

1. **每个跨层环境变量都要在每一层显式传递并设安全默认值**。
2. **修改文件后立即验证编译**，不要攒多个改动一起验证（容易分不清哪个改坏了）。
3. **在真机/模拟器上做端到端验证后再发版**。CI 绿 ≠ 设备可用（反例如
   LocalSocket 命名空间问题——JVM 单测和容器测试都测不到这一层）。
4. **所有在设备上遇到的问题都要回写到本文档**，无论多小——下次接手的人会感谢你。
5. **构建脚本的错误输出不要用 `tail -2` 截断**——`cargo build` 的错误在 stderr
   里，`| tail -2` 只留最后两行会丢失错误详情。用 `| { grep -q "^error" && cat || tail -2; }`
   或直接不截断。
6. **zstd 压缩时如果输出文件已存在必须加 `-f`**，否则静默退出码 1 而产出 0 字节文件。
7. **发版流程**：`git tag v0.x.y && git push origin v0.x.y` → CI 自动构建全部产物
   并发布 Release。不需要手动跑 `make dist`。
