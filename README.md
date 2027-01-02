<div align="center">

# 水印工坊

**把一整套解析引擎，装进你的手机。**

一个真正开箱即用的多平台内容解析下载工具 —— Android 原生客户端 + Windows 本地 Web 端

视频、图文、图集、实况图、BGM 都能拿；**还能按手机品牌自适应保存实况图、逐帧挑选封面、裁剪实况视频、自己合成实况图、改 MD5**（另存副本、原件一字不动）。内置 Python 运行时、ffmpeg 与 JS 引擎，装完就能用；支持抖音、快手、小红书、微博、B站、YouTube、X、微信公众号等。

[![Release](https://img.shields.io/badge/release-v2.2.2-111111?logo=github)](#)
[![Platform](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%2B)-3DDC84?logo=android&logoColor=white)](#)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.2-7F52FF?logo=kotlin&logoColor=white)](#)
[![Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)](#)
[![yt-dlp](https://img.shields.io/badge/yt--dlp-powered-red)](#)
[![License](https://img.shields.io/badge/License-MIT-blue)](#)

</div>

---

## v2.2.2 · 为什么值得升级

v2.2.1 把实况图做到了「按品牌自适应、封面逐帧选」；**v2.2.2 继续把实况、下载与授权三条线做扎实**：裁剪终于有实时预览、Cookie 分平台且能一键修复、9 个平台秒懂「这不是作品链接」、下载能扛后台与断流，授权也补上了非对称签名与加密存储。

| 能力 | v2.2.1 及之前 | **v2.2.2** |
|---|---|---|
| **实况裁剪** | 只有封面帧带实时预览，裁剪滑杆盲拖 | **裁剪实时预览**：拖起点/终点按已渲染帧同步刷新，封面位置自动夹回裁剪区间；裁剪卡与封面卡互斥展开避免双播放器 |
| **Cookie** | 一份 `cookies.txt` 大杂烩；过期只能靠猜 | **分平台 4 槽位 + 过期判定 + 一键更新**：TikTok / Instagram / YouTube / X 独立导入/补充/清除、按 `domain\|path\|name` 智能合并；失效标红并显示过期数；解析失败卡片直达对应平台并自动拉起文件选择器；会话 Cookie 新导入可替换旧值 |
| **非作品链接** | 主页/直播/搜索页走一遍失败→WebView，最后报「检查网络」 | **9 平台智能识别**：抖音 / TikTok / YouTube / Instagram / 小红书 / 快手 / B站 / 微博 / X，识别主页 / 直播 / 合集 / 搜索话题 / 其他非作品页，秒回五类精简文案；短链展开落点二次判断，不误伤作品 |
| **下载稳定性** | X 大文件 6 条长连接一次读完，任一线程断流即失败；退后台可能被冻结 | **1 MB 动态分块 + 单块自动续传**（最多 5 次退避重试）+ `Content-Range` 校验；新增 `dataSync` 前台保活服务 + 唤醒锁 + 静音进度通知，切导航 / 退前台 / 息屏继续下；半截文件失败清理、任务内原地续传 |
| **实况合成** | 偶发抽封面失败；上传已有实况图只能当静态图 | 抽封面五级回退，裁剪后按实际输出时长夹取封面位置；上传单文件实况图自动提取内嵌视频，可继续裁剪与重选封面 |
| **诊断样本** | 图片有字母但独立视频分不清，部分机型时间排序不生效 | 图片与 A/B/C 视频都带大号 A–E 字母；时间按 A 最旧 → E 最新写入并按品牌/系统版本自适应 + 回读校验，报告升级 schemaVersion 3 |
| **授权与安全** | HMAC 凭证只看非空、明文存偏好、签名校验可被历史证书放行 | **ES256 非对称凭证**（客户端公钥本地验签、绑定密钥/设备码/过期）；Keystore AES-GCM 加密存储并迁移旧明文；严格单签名者 + 多点复查；注入/调试硬拦截，Root/模拟器保持软策略；老用户升级后**无需重输密钥**（联网一次静默换发） |
| **包体与兼容** | arm64 约 28.5 MB，仅 64 位 | **arm64 约 24.3 MB**（ffmpeg 最小化 15.3 MB → 5.33 MB，功能/界面不变；含诊断字母视频素材）；新增 **32 位 armv7 兼容包**（Python 3.11） |
| **次数与权限** | 一次性 3 次免费；未授权会硬拦截部分功能 | **每天 3 次**（次日 0 点重置、时间回拨不重置）；下载 / MD5 / 实况合成未授权可继续存私有目录并明确提示，实况诊断必须授权；兼容 Android 8.0–10 存储权限 |

> 一句话：**v2.2.1 让实况更好玩，v2.2.2 让它更稳、更安全、更省心。**

---

## 它解决什么问题

市面上的同类工具，大多是在线网页或小程序：链接要发到别人的服务器解析，广告、次数限制很常见，而且通常只处理视频——**实况图往往只给静态图和一段视频，不能返回真正的实况图**。桌面开源工具能力更全，但装完通常还要自己配 Python、ffmpeg、Node 环境。

这个项目走的是另一条路：

> **把一个完整的解析引擎塞进 APK 里，链接只在本地处理。**

Python 3.12 运行时、ffmpeg、QuickJS 全部随包分发（ffmpeg 和 QuickJS 用 NDK 自行交叉编译），装完打开即用；没有第三方解析服务器，没有广告和配额。

它真正稀缺的地方不是「能下视频」，而是：

- **实况图**：能解析、能下载、能按品牌补相册动态照片标记，还能裁剪、逐帧选封面、上传已有实况图重新合成；同类工具里支持到这个程度的很少。
- **图集 / 图文 / BGM**：视频之外的形态也能拿，作品配乐可解析、试听、下载。
- **本地处理与透明排障**：链接、Cookie、产物都不经第三方服务器；失败时给中文可读原因，不把 yt-dlp 英文报错甩给用户。
- **不误伤**：粘贴主页 / 直播 / 合集 / 搜索页会直接告诉你「这是作者主页链接，当前只支持单条作品」，而不是让你反复换节点重试。

---

## 实测平台支持

以下结果均在真机（vivo V2425A / Android 17 / arm64-v8a）逐条验证（另含 Redmi、OPPO Reno11 5G、真我 GT Neo 5 SE 实况专项验证）：

| 平台 | 解析 | 下载 | 在线播放 | 是否需额外配置 |
|---|:---:|:---:|:---:|---|
| **B站** | ✅ 1080p / 番剧 | ✅ | —（分轨流） | 无 |
| **YouTube** | ✅ 1080p | ✅ | —（分轨流） | 需 VPN；遇机器人验证可导入 Cookie 重试 |
| **X（推特）** | ✅ 视频 / 图片 · 图集 · 多视频 · 图文混排 · 动图 | ✅ 无水印 | ✅ | 无；部分链接自动规范化重试 |
| **抖音** | ✅ 视频 / 图文 · 图集 · 实况图；受限作品快速返回原因 | ✅ 无水印 | ✅ | 无 |
| **快手** | ✅ 视频 / 图集（实况仅静态图） | ✅ | ✅ | 无 |
| **小红书** | ✅ 视频 / 图文 · 图集 · 实况图；过期链接精确提示 | ✅ | ✅ | 应用内登录一次（会挤掉电脑网页版） |
| **微博** | ✅ 视频 / 图文 · 图集 · 实况图 · 动图 · 音频 · 头条文章 | ✅ | ✅ | 无 |
| **微信公众号** | ✅ 文章内视频 / 图文 · 贴图 · 实况图（图片消息） | ✅（贴图优先原图） | ✅ | 无 |
| **微信视频号** | ⚠️ 仅预览标题 / 作者 / 封面 | — | — | 视频不可下载 |
| TikTok | ⚠️ 仅单条视频解析/下载；预览 CDN 403 暂停中，`/photo/` 不支持 | ✅ | ⚠️ | 需地区节点 + Cookie |
| Instagram | ⚠️ 仅视频 / Reels / IGTV（纯图片、图集不支持） | ✅ | ✅ | 需 Cookie 登录 |

> YouTube 若提示「Sign in to confirm you're not a bot」，通常是出口 IP 被风控：先换节点，仍失败再导入已登录 Cookie（带 Cookie 可能让部分视频画质下降）。
>
> 「在线播放」打「—」的是站点本身只给音视频分离的流，下载后即可在应用内播放。
>
> 所有支持平台均已接入**非作品链接识别**：主页 / 直播 / 合集 / 搜索话题 / 其他非作品页面直接给精简提示，不再误报网络错误。

---

## 核心亮点

### 1. 实况图：按品牌自适应，写对该写的字段

Android 没有统一的实况照片格式：vivo / iQOO 用 `live_photo` 媒体库字段 + JPEG 尾部私有段；小米 / Redmi / POCO 走 Motion Photo（JPEG + XMP + 内嵌 MP4）；OPPO / 一加 / realme 走 O Live Photo（`OpCamera` XMP + EXIF 标记 + MPF + 尾部 MP4）；其他品牌保守双文件。

首次启动识别并缓存设备画像，之后每次保存按策略分流，**只处理本次写出的文件**，历史实况图一字节不动：

| 品牌 / 系统 | 保存策略 | 状态 |
|---|---|---|
| **vivo / iQOO** | 同名双文件 + `live_photo` + 144B 级尾段 | 真机验证通过 |
| **小米 / Redmi / POCO** | 单文件 Motion Photo | 红米真机标识 / 播放 / 编辑全通过 |
| **OPPO / 一加 / realme** | 单文件 O Live Photo（E 方案） | Reno11 5G 真机保存 + 微信跨品牌分享通过；真我 GT Neo 5 SE 诊断验证仅 E 被识别（生产保存 / 裁剪 / 分享待复验） |
| **其他未验证品牌** | 保守同名双文件，不写厂商私有数据 | 配合内置诊断工具逐步开放 |

### 2. 实况合成：裁剪有预览，封面逐帧选

- **裁剪实时预览**：折叠「裁剪视频」卡片支持起点/终点双滑杆，暂停态预览框随拖动实时刷新对应帧；封面位置自动夹回裁剪区间；
- **封面帧自由选**：190dp 暂停预览 + 毫秒级滑杆，拖动按已渲染帧刷新，保存用同一毫秒精确抽帧；裁剪卡与封面卡互斥展开；
- **上传已有实况图**：单文件实况图自动提取内嵌视频到视频槽，可裁剪、重选封面、重新合成；vivo 分离式实况图仍需手动配对 mp4；
- **裁剪引擎**：MediaCodec 帧级重编码 + 音轨原样搬运（±900ms 校验），失败回退 ffmpeg 关键帧裁剪；
- **抽帧兜底**：快速定位 → 精确 seek → 目标前 1 秒 → 首帧多级回退，不再偶发「从视频抽取封面失败」。

### 3. Cookie：分平台、能校验、可一键修复

设置页 4 个独立槽位（TikTok / Instagram / YouTube / X），互不覆盖：

- 导入时校验 Netscape 7 列格式、域名归属、至少一条未过期、5 MB 上限；
- 按 `domain|path|name` 合并，新条目过期时间不早于旧值才替换；过期条目丢弃，会话 Cookie 保留；
- 显示 `已导入 N 条 · 已过期 M 条` / `未导入`，失效标红并记录失效时间与原因；
- 解析失败卡片「去更新 Cookie / 去导入 Cookie」点一下直跳设置页并拉起对应平台文件选择器；解析成功、重新导入或清除时自动清失效标记。

### 4. 非作品链接：9 平台统一说人话

抖音、TikTok、YouTube、Instagram、小红书、快手、B站、微博、X 全部接入 `non_work_link_hint`：

- 先放行作品形态（含各平台短链、`modal_id=` 根路径、X 的 `/video/1`、YouTube `/live/<id>` 等），再拦截主页 / 直播 / 合集 / 搜索话题 / 其他非作品页；
- 五类精简文案：「这是 X 作者主页链接，当前只支持单条作品。请点开具体作品后复制链接。」等；
- 短链展开后二次判断（抖音、快手），WebView 兜底页提前退出，报错回显链接也能识别；未命中的一律放行，不误伤作品。

### 5. 下载：扛断流、扛后台

- **直链分块续传**：1 MB 动态分块 Range 请求，单块断流/提前 EOF 保留已写偏移自动续传，最多重试 5 次（0.4s→2s 退避）；校验 `Content-Range` 防服务端忽略 Range；
- **后台保活**：`dataSync` 前台服务 + `PARTIAL_WAKE_LOCK` + 静音进度通知，切底部导航 / 退出前台 / 息屏继续下载；结束自动停止并释放；
- **错误文案更准确**：下载中断与解析失败文案分离；半截文件最终失败清理、不留坏文件；
- **应用内更新**：6 连接 1 MB 动态分片并发下载 Release 附件，进度条 + 一键调起系统安装器；按设备 ABI 自动选 arm64 / armv7 包。

### 6. 授权与防逆向（P0 核心加固）

- **ES256 非对称凭证**：Worker 用 P-256 私钥签发 `v2.<payload>.<签名>`，App 只内置公钥，本地校验签名 + 密钥 + 设备码 + 过期时间，伪造 token 无效；旧版 HMAC 凭证首次联网校验通过后自动换发 v2；
- **Keystore 加密存储**：授权状态与试用次数用 Android Keystore 不可导出的 AES-256 密钥 + AES-GCM 加密；自动迁移旧明文并删除旧键；
- **签名与环境校验**：严格单签名者校验（拒绝重签名 / 历史证书放行），`onCreate` / `onResume` / 每次解析前多点复查；检测到 Frida / Xposed / Zygisk 等注入或调试器附加直接全屏硬拦截；Root / 模拟器保持软策略（仅关闭未激活免费试用）；
- **次数规则**：未激活每天 3 次，次日 0 点重置，时间回拨不重置；已激活无限制；
- **离线**：已激活设备本地凭证 30 天有效，联网自动续期（到期前 15 天起）；老用户升级后联网一次静默换发即可，**无需重新输入密钥**（需先部署新版 Worker）。

### 7. 改 MD5 —— 写进容器自己的元数据位

视频走 ffmpeg 无损重封装（`-c copy` + comment 随机串），图片走 PNG `tEXt` / JPEG `COM` 段；原件只读，另存副本；未授权不硬拦截，可继续存应用私有目录。真机上用 `md5sum` 核对过：成品指纹等于界面显示值，原件指纹不变。

### 8. 解析体验与本地引擎

- 抖音提速：普通图集约 2.0 秒、视频约 2.4 秒、受限作品约 0.74 秒返回中文原因；短链只展开一次，BGM 歌名后台补查；
- X 链接自动规范化（`/i/web/status/`、去除跟踪参数）；FxTwitter 404/401/403 非致命继续 yt-dlp；
- 图集 / 实况 BGM 喇叭在作者行最右，静音不预载、点击循环、实况原声共存；
- 解析历史「复制链接」与「打开原视频 / 原音频」并排一行；
- 系统分享直达：在 B站 / 抖音 / YouTube 等客户端「分享 → 视频解析下载」自动填链接并解析；
- 内置引擎：Chaquopy CPython 3.12（arm64）/ 3.11（armv7）+ yt-dlp 2026.12.12 + 自编译 ffmpeg 9.0.2（最小化组件）+ QuickJS-NG 0.17.0。

---

## 架构

```
┌─────────────────────────── Android 客户端 ───────────────────────────┐
│                                                                      │
│  Compose UI ─ 解析 / 历史 / 实况 / MD5 / 设置 + 底部下载进度条          │
│      │                                                               │
│      ├── Media3 / ExoPlayer   播放 / 实况裁剪与封面选帧（TextureView）  │
│      ├── Coil                 封面图                                   │
│      └── WebView              抖音 / 小红书 / 微博 / 公众号 浏览器链路     │
│                                                                      │
│  安全层：SecurityGuard（签名/注入/调试） · LicenseToken（ES256 本地验签） │
│          SecureStore（Keystore AES-GCM） · DownloadKeepAliveService     │
│                                                                      │
│  ────┼──────────────────────  ← Kotlin / Python 边界 ────────────────│
│      │                                                               │
│  Chaquopy 内嵌 CPython 3.12 / 3.11                                    │
│      │                                                               │
│      ├── yt-dlp                解析 / 下载（进程内 Python API）        │
│      ├── ffmpeg（自编译）       合流 / 实况抽帧 / 裁剪兜底 / GIF        │
│      ├── QuickJS-NG（自编译）   YouTube n-sig 挑战求解                 │
│      └── SQLite                解析历史                               │
│                                                                      │
│  本地能力：DeviceProfile 品牌画像 · LivePhotoSynth 实况合成 ·           │
│           VideoTrimmer 视频裁剪 · CookieStore 分平台 Cookie ·           │
│           LiveDiagAnalyzer 实况诊断 v2 · MD5 容器元数据改写              │
│                                                                      │
└──────────────────────────────────────────────────────────────────────┘

授权服务（Cloudflare Worker + KV）：一机一码绑定 · ES256 v2 凭证签发与校验
管理后台 /admin：生成密钥 / 停用 / 解绑 / 备注 / 审计日志
```

---

## 快速开始

### 直接用现成包（不需要构建环境）

- **发布页**：<https://github.com/xiayuyang750/multi-platform-video-downloader/releases>（最新 **v2.2.2**）
- **64 位主包**：[`releases/水印工坊-2.2.2.apk`](releases/水印工坊-2.2.2.apk)，约 24.3 MB，arm64-v8a，`versionCode 222`
- **32 位兼容包**：[`releases/水印工坊-2.2.2-armv7.apk`](releases/水印工坊-2.2.2-armv7.apk)，约 24.0 MB，armeabi-v7a（Python 3.11，待 32 位真机验证）
- 支持 Android 8.0（API 26）及以上；两个包同签名、同版本号，按机型二选一安装；旧版数据保留，直接覆盖安装即可
- 已激活老用户升级后**无需重新输入密钥**：联网启动一次自动完成凭证换发（需授权服务端已更新）

### 从源码构建

#### 环境要求

- JDK 17+（本项目用 JDK 21 验证）
- Android SDK（platform 37、build-tools 36.0.0）
- NDK r30（仅重建原生二进制时需要）
- Python 3.12（arm64 主包构建期供 Chaquopy 使用）；32 位包需 Python 3.11

#### 构建

```bash
# 1. 编译原生二进制（首次或需要更新时执行，产物在 jniLibs/）
"$GIT_BASH" android/tools/build-ffmpeg.sh
"$GIT_BASH" android/tools/build-quickjs.sh

# 2. 构建 64 位正式包（授权地址默认内置正式 Worker，直接打包即可激活）
gradle -p android assembleRelease --offline

# 3. 构建 32 位兼容包（按 ABI 自动切换 Python 3.11 与 armv7 原生库）
gradle -p android assembleRelease -Pabi=armeabi-v7a --offline

# 4. 安装到设备
adb install -r android/app/build/outputs/apk/release/水印工坊.apk
```

> 构建期会拦截含 `not-configured` 的授权地址，避免再打出无法激活的坏包；换自定义域名或本地联调可用 `-PlicenseBaseUrl=...` 覆盖。
>
> 两个原生库体积较大，未纳入版本控制，由脚本生成；签名 keystore 与口令同样不入库。

#### 授权服务端（Cloudflare Worker）

源码在 [`server/worker.js`](server/worker.js)。部署步骤与所需环境变量见 [`server/README.md`](server/README.md)：KV 绑定 `LICENSES`，机密变量 `LICENSE_PRIVATE_KEY`（ES256 签发私钥，**仅服务器**）、`LICENSE_SECRET`（兼容旧版 HMAC）、`ADMIN_TOKEN`（管理后台口令）。本机部署用的含凭证直贴文件被 `.gitignore` 排除，不会进仓库或 APK。

---

## 安装包大小拆解

以 arm64 主包（约 24.3 MB）为例，体积大头是随包分发的解析引擎，不是界面代码：

| 组成 | 约占 | 说明 |
|---|---|---|
| Python 运行时 | 约 17 MB（约 70%） | Chaquopy 内置 CPython 3.12（32 位包为 3.11）、标准库与 yt-dlp 等依赖 |
| 应用代码与界面资源 | 约 2.7 MB（约 11%） | Kotlin / Compose 界面、图标与资源 |
| ffmpeg 原生库 | 约 2.5 MB（约 10%） | 已改为按需组件构建（全量约 15.3 MB，压缩后约 2.5 MB） |
| 实况诊断样本 | 约 1.5 MB（约 6%） | 内置 5 个诊断素材（图片 + 4 段视频，均带字母标识） |
| QuickJS-NG | 约 0.6 MB（约 2%） | YouTube 挑战求解用 JS 引擎 |

> 所有引擎都在本地运行，不依赖第三方解析服务器；除 Python 运行时外，其余各项合计约 7 MB。

---

## 项目结构

```
yt-dIp/
├── android/                     Android 原生客户端
│   ├── app/src/main/
│   │   ├── java/com/ytdlp/android/
│   │   │   ├── MainActivity.kt              入口 + 系统分享 + 安全拦截页
│   │   │   ├── SecurityGuard.kt             签名 / 注入 / 调试 / Root / 模拟器自检
│   │   │   ├── DownloadKeepAliveService.kt  下载后台保活前台服务
│   │   │   ├── DouyinActivity.kt / XhsActivity.kt / WeiboActivity.kt  WebView 兜底页（含非作品早退）
│   │   │   ├── FeedbackActivity.kt / LiveDiagActivity.kt / ProbeActivity.kt
│   │   │   ├── license/                     授权：LicenseApi / LicenseStore / LicenseToken / SecureStore / DeviceId
│   │   │   ├── engine/                       Kotlin ↔ Python 桥接、CookieStore、DeviceProfile、UpdateChecker
│   │   │   └── ui/                          Compose 界面（解析 / 历史 / 实况 / MD5 / 设置 / 反馈 / 诊断）
│   │   │       ├── LiveScreen.kt            实况合成：裁剪预览 + 封面帧 + 开发者覆盖
│   │   │       ├── VideoTrimmer.kt          视频裁剪（MediaCodec 帧级 + ffmpeg 兜底）
│   │   │       ├── LivePhotoSynth.kt / LiveDiagAnalyzer.kt / LiveDiagScreen.kt
│   │   │       └── Md5Screen.kt / Md5Media.kt / BrandIcons.kt …
│   │   ├── python/                          引擎层（yt-dlp、直链续传、非作品识别、实况、历史、x_fallback）
│   │   └── jniLibs/<abi>/                   自编译原生库（arm64-v8a / armeabi-v7a）
│   └── tools/                               交叉编译脚本（ffmpeg / QuickJS）
│
├── releases/                    安装包：水印工坊-2.2.2.apk / 水印工坊-2.2.2-armv7.apk（及历史版本）
├── server/                      授权 Worker（worker.js、worker.test.mjs、wrangler.toml、README）
├── docs/                        开发文档、发布说明、调研与实测报告
└── windows/                     Windows 本地 Web 端（本版未同步 Android 新功能）
```

---

## 踩过的坑（节选）

| 问题 | 原因与解法 |
|---|---|
| X 大文件下载到一半就断 | 直链按 6 条长连接一次读完且无重试，单连接 EOF 即整任务失败。改 1 MB 动态分块 + 单块续传重试 + `Content-Range` 校验 |
| 实况合成偶发抽封面失败 | 定位点可能落到最后一帧之后，且旧 `cover.jpg` 残留会被误判成功。抽帧前删旧文件 + 多点回退 |
| 诊断样本在真我上图片、视频分开排列，三组视频分不清 | realme UI 7 图片按 EXIF 派生时间排、视频走另一时间，且相册不合并同名 jpg+mp4。图片与 A/B/C 视频烧大号字母；时间按 A 最旧 → E 最新写入，OPPO / 一加 / realme 且 Android 16+ 改为入库后二次写回，生成后回读校验并自动兜底 |
| 粘贴主页/直播链接提示「检查网络」 | 旧版掉进 WebView 兜底超时。新增 9 平台非作品识别，入口、短链落点、WebView 三处早退 |
| 重签名包里签名校验无效 | 旧代码用历史证书列表 `any` 匹配，改包后仍可能放行。改 `apkContentsSigners` 严格单签名者 |
| 改 SharedPreferences 可伪造授权/重置试用 | 迁入 Android Keystore AES-GCM 加密存储，旧明文自动迁移删除 |
| 授权凭证只看非空 | 改 ES256 非对称签名，客户端内置公钥本地验签，绑定密钥、设备码、过期时间 |
| 新装激活提示「授权服务器还没有配置」 | 旧版默认地址是占位符，漏传参就打出坏包。默认内置正式 Worker 地址并加构建期拦截 |
| 保存一张新实况图，相册最新全是旧图 | 旧版扫描整个 `Download` 重写历史文件。改为只处理 Python 回传的本次 `files` 清单 |
| 拖动封面滑杆松手才刷新 | 防抖会不断取消上一次 seek。改 `VideoFrameMetadataListener` 等帧渲染 + `conflate` 取最新值 |
| `adb input text` 变成中文乱码 | 中文输入法把 ASCII 当拼音转换；自动化测试时临时禁用输入法 |
| 小米 / OPPO 单文件实况不识别 | 不能只写 XMP：OPPO 还需 EXIF `UserComment=oplus_8388608` + MPF + 尾部 MP4；小米时间戳写 0 也能识别 |
| 图集下载提示显示 `Download` | 图集 `path` 是目录。改从 `files` 取真实文件名并按主干去重 |

---

## 已知限制

- **TikTok**：视频预览被 CDN 403 拒绝（已复现 10 个格式含 H.264/H.265，补 Referer / 优先 H.264 无效），本版暂停；`/photo/` 图集需单独实现图文解析；
- **32 位包**：已产出 `armeabi-v7a` 包，待 32 位老设备真机验证安装启动、引擎自检、解析下载与 ffmpeg 合流 / 裁剪兜底；
- **授权离线**：凭证本地有效期 30 天，联网自动续期；连续 30 天完全断网需联网校验一次（不用重输密钥）。更新到 v2.2.2 后首次使用也需联网一次完成旧凭证换发；
- **试用次数**：仍为本地计数，清应用数据 / 重装会重置（服务端按设备记账未实施）；Root / 模拟器禁用未激活免费试用；
- **境外站点**：X / YouTube / Instagram 受代理与上游速度影响，通常 4–6 秒或更久；YouTube 可能触发机器人验证；Instagram 纯图片 / 图集、TikTok `/photo/` 不支持；
- **真我 GT Neo 5 SE**：实况诊断与策略验证通过（realme UI 7.0 / Android 16，仅 E 单文件 O Live Photo 被相册识别），生产保存 / 裁剪 / 分享待该机复验；该机相册不接受自定义排序时间、也不合并同名图片与视频，诊断样本直接按画面字母辨认；
- **其他**：微信视频号仅预览元数据、视频不可下载；快手实况仅静态图；Windows 本地 Web 端未同步本版新功能；实况诊断页与内置样本保留在正式包中。

---

## 免责声明

本项目仅供**个人学习与技术研究**使用。请遵守目标平台的用户协议与著作权法律，不要用于商业用途或大规模抓取。下载的内容版权归原作者所有。

---

## License

MIT
