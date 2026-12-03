# proroom

**proroom** 是 [proroot](https://github.com/coderredlab/proroot) 项目 README 中提到的那款「独立 Android App」：以 proroot 为内核，把一套完整的 glibc Linux 用户空间装进一个 APK，并内置 **MCP 服务器**，让任何支持 MCP 的 AI 直接管理这台手机上的 Linux 系统。

无需 root、无需 Termux、无需 VNC。装好就能用。

```
你的 AI 客户端  ──MCP over HTTP──▶  proroom  ──proroot──▶  Ubuntu (glibc, arm64)
                                     │
                                     ├── 命令执行 / 文件读写
                                     ├── 系统安装 / 删除 / 多系统
                                     └── 备份 / 导出 / 导入 / 还原
```

---

## 它解决什么问题

手机上跑 Linux 的方案很多，但都停在「人手动敲命令」。proroom 的目标是让 AI 成为运维者：

- AI 通过 MCP 看到系统状态、执行命令、读日志、改配置；
- 出错时自己诊断（`proroom_diagnostics`）、自己修（`proroom_exec` + `proroom_fs_write`）；
- 动手前先备份（`proroom_backup_create`），搞坏了自动还原（`proroom_backup_restore`）；
- 换机或扩容时整机导出导入（`proroom_export` / `proroom_import`）。

## 功能

| 模块 | 说明 |
|---|---|
| Linux 运行时 | 基于 proroot（LD_PRELOAD + 二进制补丁，零 ptrace 开销），真 glibc，可跑 Node.js / Python / git / Chromium |
| 多系统 | 同时安装多个 rootfs，随时切换，互不干扰 |
| 终端 | 内置终端界面，支持 ANSI 颜色、命令历史、长任务流式输出 |
| MCP | 33 个工具，覆盖执行、文件、系统生命周期、备份恢复、运行时检查与热修复 |
| 备份 | 整机 tar.gz 快照，保留权限 / 符号链接 / 硬链接，可增量管理多份 |
| 导出 / 导入 | 整机打包到 `/sdcard/Download`，或从任意 tar.gz 导入为新系统 |
| 还原 | 一键回滚，还原前自动快照当前系统 |
| 诊断 | 原生库、执行权限、guest shell、DNS、磁盘逐项自检并给出修复建议 |

## 安装

从本仓库 [Releases](../releases/tag/proroom-latest) 下载 `proroom-*.apk`，直接安装（需要允许「安装未知来源应用」）。

- 要求：Android 8.0+（API 26），arm64-v8a
- 首次打开后到「系统」页安装 Ubuntu（约 30MB，需联网）
- 想读写 `/sdcard/Download`，到「设置 → 全部文件访问」授权

## 连接 AI 客户端

App 首页顶部会显示 MCP 地址，形如 `http://192.168.1.23:8765/mcp`。手机和电脑需在同一局域网。

**Claude Code / CodeBuddy**

```bash
claude mcp add --transport http proroom http://192.168.1.23:8765/mcp
```

**Claude Desktop / Cursor / 其他 JSON 配置的客户端**

```json
{
  "mcpServers": {
    "proroom": {
      "type": "http",
      "url": "http://192.168.1.23:8765/mcp"
    }
  }
}
```

**不需要局域网**时，用 adb 转发（更安全）：

```bash
adb forward tcp:8765 tcp:8765
# 然后把客户端指向 http://127.0.0.1:8765/mcp
```

**加访问令牌**：设置页填入 token 后，客户端需带请求头：

```json
{
  "mcpServers": {
    "proroom": {
      "type": "http",
      "url": "http://192.168.1.23:8765/mcp",
      "headers": { "Authorization": "Bearer 你的令牌" }
    }
  }
}
```

> 未设令牌时，同一局域网内任何人都能连上这个 MCP 端点。公共网络下务必设置令牌，或关闭「局域网访问」改用 adb 转发。

## MCP 工具

### 系统
| 工具 | 用途 |
|---|---|
| `proroom_status` | 设备、运行时、已装系统、MCP 地址、磁盘 |
| `proroom_diagnostics` | 全项自检 + 修复建议 |
| `proroom_list_systems` | 已装系统清单 |
| `proroom_install_system` | 安装 Ubuntu 24.04 / 22.04 或任意 arm64 rootfs URL |
| `proroom_delete_system` | 删除系统（保留备份） |
| `proroom_progress` | 查询安装 / 备份 / 还原进度 |

### 执行
| 工具 | 用途 |
|---|---|
| `proroom_exec` | 在 guest 里以 fake root 执行命令，返回 stdout/stderr 与退出码 |
| `proroom_exec_start` | 后台启动长任务，立即返回 job id |
| `proroom_job_output` | 增量读取任务输出（带 offset） |
| `proroom_job_kill` | 终止任务及其整个进程树 |
| `proroom_jobs` | 最近任务列表 |

### 文件（直接操作 rootfs，无需起进程）
| 工具 | 用途 |
|---|---|
| `proroom_fs_list` / `proroom_fs_stat` | 列目录 / 元信息 |
| `proroom_fs_read` / `proroom_fs_write` | 读 / 写（文本或 base64） |
| `proroom_fs_delete` / `proroom_fs_move` | 删 / 移动 / 复制 |
| `proroom_fs_mkdir` / `proroom_fs_chmod` | 建目录 / 改权限 |

### 备份与迁移
| 工具 | 用途 |
|---|---|
| `proroom_backup_create` | 整机快照 |
| `proroom_backup_list` / `proroom_backup_delete` | 管理快照 |
| `proroom_backup_restore` | 还原（默认先自动快照） |
| `proroom_export` | 导出整机或指定备份到设备路径 |
| `proroom_import` | 从设备路径导入为新系统 |
| `proroom_verify_backup` | 只读校验归档是否可还原 |
| `proroom_pull` / `proroom_push` | 单文件在 guest 与设备之间搬运 |

### 其他
`proroom_network`、`proroom_config_get`、`proroom_config_set`、`proroom_launcher_inspect`、`proroom_logs`。

`proroom_launcher_inspect` 返回下一次 exec 的完整 argv、解析后的 bind 表、环境变量与 5 个原生库的 sha256。
启动类问题先用它定位，再用 `proroom_config_set {"binds":[...]}` 热修，无需重新打包：
bind 支持 `host:guest`，裸路径会被自动展开成 `host:host`。

## 一个典型的 AI 会话

```
用户：帮我在手机上装个 Python 环境，跑个定时爬虫

AI → proroom_status()                        # 看有没有系统
AI → proroom_install_system("ubuntu")        # 没有就装
AI → proroom_exec("apt-get update && apt-get install -y python3 python3-pip cron")
AI → proroom_fs_write("/root/spider.py", ...)
AI → proroom_exec("crontab -l")              # 发现没有 cron 服务，改用 while 循环
AI → proroom_exec_start("nohup sh /root/loop.sh > /root/loop.log 2>&1 &")
AI → proroom_backup_create("ubuntu", "爬虫可用状态")
```

出问题时 AI 会自己跑 `proroom_diagnostics`，读 `proroom_logs`，然后用 `proroom_exec` 或 `proroom_fs_write` 修。修坏了就 `proroom_backup_restore`。

## 架构

```
proroom/
└── app/src/main/
    ├── assets/ui/index.html          单页界面（无框架、无 CDN）
    └── java/io/proroom/app/
        ├── core/
        │   ├── Proroot.kt            封装 proroot 启动参数与环境
        │   ├── JobManager.kt         进程 + 输出流 + 超时 + 进程树清理
        │   ├── RootfsManager.kt      下载 / 解压 / 安装 / 校验
        │   ├── Archive.kt            tar.gz 打包解包（保留 mode/symlink/hardlink）
        │   ├── BackupManager.kt      备份 / 还原 / 导出 / 导入
        │   ├── FsApi.kt              rootfs 内文件读写（防目录穿越）
        │   └── Diagnostics.kt        自检
        ├── mcp/
        │   ├── McpServer.kt          Streamable HTTP + JSON-RPC 2.0
        │   └── McpTools.kt           33 个工具
        └── ui/MainActivity.kt        WebView + JS bridge
```

几个关键设计：

1. **proroot 是 PIE 可执行文件，不是 JNI 库。** 五个 `.so` 放在 `jniLibs/arm64-v8a/`，构建时 `useLegacyPackaging = true` 让它们解压到 `nativeLibraryDir` 并带执行位，然后用 `ProcessBuilder` 直接拉起。
2. **备份用 Java 层实现，不依赖 guest 里的 tar。** 系统坏了也能备份、还原。
3. **文件路径全部做 canonical 校验**，guest 里的软链接无法穿透到 App 私有目录或宿主文件系统。
4. **MCP 走 HTTP 而不是 stdio**：手机上没有 stdin/stdout 给客户端用，Streamable HTTP 是唯一合理的选择。

## 构建

本地：

```bash
cd proroom
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

CI：推送到 `main` 自动构建，产物同时上传为 artifact 并更新 `proroom-latest` 这个滚动 release。

## 与上游同步

这是一个 fork，`arm64-v8a/` 下的二进制来自上游。`.github/workflows/proroom.yml` 每天自动：

1. `git fetch upstream && git merge -X ours upstream/main`
2. 有变化就 push，然后重新构建 APK

`-X ours` 只在**冲突**时保留本地版本；上游对二进制和 README 的正常更新会照常合入。所有本地代码都在 `proroom/` 子目录，上游从不触碰这个目录，所以 MCP 功能不会被覆盖。

## 许可证与致谢

- proroot 二进制：© [coderred](https://github.com/coderredlab/proroot)，按其许可证在完整应用包内原样分发，未做修改。App 关于页已按要求标注来源。
- 本仓库中 `proroom/` 目录下的代码：MIT。

proroot 的许可证不允许分发**修改过**的二进制。本项目只做打包与调用，不修改其二进制；如果你需要改造运行时本身，请直接联系上游作者。
