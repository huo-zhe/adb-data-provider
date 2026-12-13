# ADB Data Provider · 可调试数据目录

> 把**可调试应用（`android:debuggable="true"`）的 `/data/data/<包名>`** 提供给 **MT 管理器 / NP 管理器** 等使用。
> 本应用只负责把数据供给出去，文件管理功能由 MT/NP 自己完成。

## 两种接入方式

| 方式 | 适用 | 说明 |
|---|---|---|
| **SAF 本地存储**（DocumentsProvider） | MT 管理器 | 添加到「本地存储」即可像普通目录一样浏览 |
| **WebDAV**（内置 HTTP 服务） | NP 管理器 / 其他客户端 / AI | 有的管理器用 SAF 访问大目录会卡；WebDAV 一次请求拿整个目录，更稳更快 |

## 原理

```
MT/NP ──SAF 或 WebDAV──▶ 本应用 ──Shizuku(shell)──▶ run-as <包名> ──▶ /data/data/<包名>
```

- 权限来自 **Shizuku**（shell，不是 root）；
- 通过 `run-as` 以目标应用身份读取它自己的私有目录；
- 因此**只对 `debuggable=true` 的应用有效**，普通 release 包无 root 无法访问。

## 使用

1. 手机安装并启动 **Shizuku**（无线调试或 root 方式）；
2. 打开本应用，点 **① 请求 Shizuku 权限** 并允许；
3. 点 **② 刷新可调试应用列表**（结果会缓存）；
4. 建议点 **③ 允许后台常驻**（电池优化白名单），避免系统回收导致 WebDAV 断开；
5. 接入：
   - **MT 管理器**：添加本地存储 → 选「可调试应用数据」→ 授权；
   - **NP 管理器 / 其他客户端**：添加 WebDAV → 填界面上的**局域网地址**。

界面会显示两个地址，都可点按钮复制：

- **本地地址** `http://127.0.0.1:18888/` —— 手机本机上的 App 使用；
- **局域网地址** `http://<手机IP>:18888/` —— 电脑或同网段的其他设备使用。

端口可在界面里修改（默认 18888），改完点「应用新端口」。

WebDAV 路径映射：

```
http://<手机IP>:18888/                  -> 可调试应用列表
http://<手机IP>:18888/<包名>/           -> /data/data/<包名>
http://<手机IP>:18888/<包名>/<相对路径> -> /data/data/<包名>/<相对路径>
```

## 给 AI 用

**把 WebDAV 的局域网地址发给 AI 即可**，例如：

```
http://<手机IP>:18888/
```

- AI 支持 HTTP `GET` 就能读文件；
- 要列目录需要支持 `PROPFIND`（WebDAV）；
- 也可以在电脑上把它**映射成网络驱动器**，让 AI 按本地路径访问。

## 已知限制

- 只能访问 `debuggable=true` 的应用；
- 每次读写都经过 Shizuku 子进程，超大文件会比本地慢；
- WebDAV 监听局域网且**没有鉴权**，请只在可信网络中使用。

## 构建

需要 JDK 17+、Android SDK（platform 34 / build-tools 34.0.0）。

```bash
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release-unsigned.apk
# 自行 zipalign + apksigner 签名
```

或用 Android Studio 直接打开本目录构建。

> 签名密钥（`*.keystore` / `*.jks`）与构建产物已在 `.gitignore` 中排除，请勿提交。

## 项目结构

```
app/src/main/java/com/huozhe/adbdata/
  App.kt                    进程启动即架 WebDAV、预热 Shizuku
  MainActivity.kt           授权 / 扫描 / 地址复制 / 端口设置
  Shell.kt                  Shizuku 执行层（常驻会话 + 一次性进程）
  AppCache.kt               可调试应用扫描与缓存
  DataDocumentsProvider.kt  SAF 文档提供器（MT 用）
  WebDavServer.kt           最小 WebDAV 实现
  WebDavService.kt          WebDAV 前台服务
  DavServerManager.kt       WebDAV 实例管理（进程内单例）
  BootReceiver.kt           开机自启
```

## 致谢 / 依赖

- [Shizuku](https://github.com/RikkaApps/Shizuku)（`dev.rikka.shizuku:api` / `:provider`）
- [NanoHTTPD](https://github.com/NanoHttpd/nanohttpd)
- [Kotlin](https://kotlinlang.org/) / [AndroidX](https://developer.android.com/jetpack)

## License

[MIT](LICENSE)
