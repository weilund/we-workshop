<div align="center">

<h1>WE 工坊（WE Workshop）</h1>

<a href="https://github.com/deepseek-ai/deepseek-harness"><img src="https://img.shields.io/badge/powered_by-dsh-4D6BFE?style=flat-square&logo=deepseek&logoColor=white" alt="powered by dsh"></a>

</div>

一个 Android 客户端，用来在手机上浏览并下载 **Wallpaper Engine**（壁纸引擎）的 Steam 创意工坊内容。

Wallpaper Engine 没有手机端，创意工坊也只能在 PC 客户端里看。这个 App 把工坊搬到了 Android：列表、筛选、搜索、详情、GIF 预览，以及**源文件下载**（保存到手机 `Download/Wallpaper WE/`）。

## 功能

- 浏览创意工坊列表：缩略图、标题、作者、订阅数
- 排序：趋势 / 最新 / 最高评分
- 筛选：类型（场景/视频/应用/网页）、分类（壁纸/预设/资源）、年龄分级（所有人/问题内容/成人）
- 搜索（支持中文）
- 筛选栏向下滚动自动收起为长条按钮，点击展开（带平滑过渡）
- 分页浏览，支持直接输入页码跳转
- 详情页：GIF 大图、标签、描述、订阅/收藏/浏览数、文件大小、跳转 Steam
- 详情页显示上传者，点击上传者可查看 TA 的其他上传内容
- 记住上一次的筛选状态（排序/类型/分类/分级/搜索词）
- **下载源文件**：登录 Steam 后把壁纸源文件（视频等）直接下载到手机 `Download/Wallpaper WE/`
- 下载列表：进度、取消、失败重试、打开所在文件夹
- 断点续传 + 失败自动重试（最多 3 次，间隔 3s / 6s / 12s）

## 数据源与原理

- **列表**：登录后通过 Steam 统一消息服务 `PublishedFileService.QueryFiles` 查询（数据源与 WE 客户端一致）；未登录时回退到 `steamcommunity.com/workshop/browse` 网页解析（匿名可见条目会更少）
- **详情**：`ISteamRemoteStorage/GetPublishedFileDetails` 接口 + Steam 社区页面
- **下载**：`javaSteam` 建立 Steam 连接 → 获取 depot 密钥 / CDN 节点 / manifest 授权码 → 从 Steam CDN 下载 manifest 与分块 → AES 解密 + zstd/xz 解压 → 写入 `Download/Wallpaper WE/`
- **网络**：需要能访问 Steam（国内需代理或 VPN，手机开全局代理 / TUN 模式即可）

## 常见问题：开着 VPN 但 Steam 登录失败

App 里有两个不同的网络通道，它们**不共用代理设置**：

| 通道 | 用途 | 受什么影响 |
| --- | --- | --- |
| OkHttp / HttpURLConnection | 创意工坊列表、详情、GIF、CDN 下载 | 系统代理、App 内「网络代理」输入框 |
| javaSteam 长连接（WebSocket/TCP） | **Steam 登录**、depot 密钥、manifest | 只受系统层 VPN/TUN 接管 |

所以会出现：**列表能刷、图片能载、下载能跑，但一登录 Steam 就超时**。

解决办法（任选其一）：

1. 把 VPN 切换为 **TUN / 全局模式**（推荐）
2. 使用分流规则时，把 `WE 工坊`（`com.prototypejust.weworkshop`）或 Steam CM 网段加入代理
3. 设置页点「连接诊断」，确认「网络/VPN」一栏是否显示 VPN 已连接

如果诊断显示 VPN 已连接但依然超时，多半是节点被 Steam 风控，换节点再试。

> 2026-12 更新：Steam 的 `ISteamDirectory/GetCMListForConnect` 目前只返回
> WebSocket 节点（`type=websockets`）；旧版 `GetCMList` 返回的 TCP 节点虽然能
> 建立连接，但登录会返回 `ServiceUnavailable`。v0.6.2 起改用 WebSocket CM，
> 并使用带主动 Ping 的连接实现，避免等待 Steam Guard 验证码时被空闲断开。

## 构建

需要 JDK 17 与 Android SDK（compileSdk 35、build-tools 35.0.0）。在根目录创建 `local.properties`：

```properties
sdk.dir=/path/to/android-sdk
```

然后：

```bash
./gradlew assembleRelease
```

产物位于 `app/build/outputs/apk/release/app-release.apk`。

> 仓库里的 Gradle Wrapper 指向腾讯云镜像（`mirrors.cloud.tencent.com`），国内网络可直接拉取 Gradle 发行版；如需官方地址，改 `gradle/wrapper/gradle-wrapper.properties` 里的 `distributionUrl` 即可。

主要依赖：`in.dragonbra:javasteam`（Steam 协议）、OkHttp、protobuf-java、BouncyCastle、zstd-jni、xz、lz4。

## 技术栈

- Java + Kotlin（仅 Steam 相关用 Kotlin）
- 单 Activity + WebView，前端为 `assets/` 下的 HTML/CSS/JS
- `javaSteam` 负责 Steam 登录（含 Steam Guard）与 CDN 下载

## 说明

- 仅供个人学习与自用；创意工坊内容版权归原作者所有，请勿二次分发
- 下载受保护的源文件需要用自己的 Steam 账号登录
- 本项目与 Valve / Wallpaper Engine 官方无关

---

[![](https://img.shields.io/badge/powered_by-dsh-4D6BFE?style=flat-square&logo=deepseek&logoColor=white)](https://github.com/deepseek-ai/deepseek-harness)

## License

[MITNC-1.0](LICENSE) (MIT + NO CLAUDE License) — MIT-style permissive terms for everyone except Anthropic, PBC and its affiliates. See [LICENSE](LICENSE).
