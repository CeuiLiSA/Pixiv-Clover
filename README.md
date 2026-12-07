<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.webp" width="96" height="96" alt="Pixiv-Clover Logo" />

# Pixiv-Clover

一款面向 Android 平台的第三方 Pixiv 客户端，提供简洁流畅的插画、漫画、动图与小说浏览体验。

[![Latest Release](https://img.shields.io/github/v/release/CeuiLiSA/Pixiv-Clover?style=flat-square&label=Release)](https://github.com/CeuiLiSA/Pixiv-Clover/releases/latest)
[![Android API](https://img.shields.io/badge/Android-6.0%2B%20%28API%2023%2B%29-3DDC84?style=flat-square&logo=android&logoColor=white)](https://developer.android.com/)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1.20-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![CI](https://img.shields.io/github/actions/workflow/status/CeuiLiSA/Pixiv-Clover/gradle.yml?branch=main&style=flat-square&label=CI)](https://github.com/CeuiLiSA/Pixiv-Clover/actions/workflows/gradle.yml)

</div>

## 项目简介

**Pixiv-Clover**（应用名称：**Clover**）是一款基于 Kotlin 开发的 Android 第三方 Pixiv 客户端。项目涵盖插画、漫画、动图（Ugoira）与小说等内容浏览，提供多维度榜单、热度排序检索、本地内容屏蔽、多账号管理与自定义界面背景等实用特性，支持 Android 6.0 及以上设备，并已适配 Android 16（Target SDK 36）及 16 KB 页面大小设备。

## 主要功能

### 内容浏览与发现
- **首页与动态**：提供「推荐」「发现」「动态」三栏视图，聚合个性化插画推荐、最新作品、推荐漫画、小说中心、热门标签、推荐用户、Pixivision 特辑以及关注画师的最新动态。
- **多维度排行榜**：支持插画排行（日榜、周榜、月榜、男性向、女性向、原创、新人）、漫画排行与小说排行浏览。
- **作品详情与互动**：支持查看作品简介、标签、系列合集、相关推荐与画师主页，提供公开/非公开收藏、公开/悄悄关注及评论回复功能。

### 搜索与内容直达
- **多类型检索**：支持插画/漫画、小说与用户关键词搜索，支持多标签组合编辑及本地搜索历史管理。
- **热度排序**：支持常规排序与热度排序浏览插画及小说搜索结果；Pixiv 会员可使用完整的热度排序，免费用户在官方发布版本中亦支持有限的热度排序（超出限制或不可用时自动回退为热度预览）。
- **ID 查询与链接跳转**：支持按作品 ID 或画师 ID 精确直达，支持解析 Pixiv 作品及画师链接，并支持通过 `pixiv://` 协议唤起对应页面。

### 原图查看、动图播放与小说阅读
- **高清原图浏览与保存**：内置支持手势缩放的原图查看器与多图分页浏览，支持单图及多图原图保存，可在设置中开启下载完成声音提醒。
- **动图（Ugoira）播放**：支持 Pixiv 动图加载与流畅播放，并在设置页提供独立的图片缓存与 GIF 缓存清理功能。
- **原生小说阅读**：支持解析小说正文、章节标题、分页及文内插图（含作者上传图片与关联 Pixiv 作品）。

### 内容过滤与个性化
- **本地屏蔽管理**：支持屏蔽指定标签、用户/作者、插画/漫画及小说，在推荐、排行、搜索等列表中自动过滤，并可在「设置 - 屏蔽管理」中随时查看或取消。
- **AI 作品显示设置**：支持同步切换 Pixiv 账号的 AI 生成作品显示或隐藏偏好。
- **自定义应用背景**：支持将纯色、本地相册裁剪图片或作品原图设为应用背景，并可调节背景模糊效果。

### 账号与个人中心
- **OAuth2 安全登录与多账号切换**：采用 Pixiv OAuth2（PKCE）登录流程，支持登录多个账号并快速切换。
- **个人数据管理**：统一管理公开/非公开收藏（插画漫画、小说）、关注/粉丝/好 P 友列表、作品管理、漫画/小说追更列表、通知中心以及本地浏览历史（插画、小说、用户）。

## 下载与安装

请前往 [GitHub Releases](https://github.com/CeuiLiSA/Pixiv-Clover/releases) 页面下载最新正式版安装包（`PixivClover_<版本号>.apk`）。

- **系统要求**：Android 6.0（API 23）及以上版本
- **完整性校验**：每个 Release 均附带安装包的 `SHA-1` 与 `SHA-256` 校验值，安装前可按需核对

## 从源码构建

### 环境要求
- **JDK**：17
- **Android SDK**：`compileSdk 36` / `minSdk 23`
- **构建工具**：项目内置 Gradle Wrapper（Gradle 8.11.1，AGP 8.10.1）

### 模块结构

| 模块 | 说明 |
| :--- | :--- |
| `:app` | Android 主应用模块 |
| `:annotations` | 编译期注解定义（`@ItemHolder`） |
| `:processor` | 编译期注解处理器，用于自动生成列表 ViewHolder 注册代码 |

### 构建与检查

```bash
# 克隆仓库
git clone https://github.com/CeuiLiSA/Pixiv-Clover.git
cd Pixiv-Clover

# 构建 Debug 安装包
./gradlew :app:assembleDebug

# 运行单元测试
./gradlew :app:testDebugUnitTest :annotations:test :processor:test

# 运行 Android Lint 检查
./gradlew :app:lintDebug
```

如需构建正式签名的 Release 安装包，请在项目根目录创建 `keystore.properties` 文件并配置 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`，随后执行：

```bash
./gradlew :app:assembleRelease
```

## 主要技术栈

- **语言与并发**：Kotlin、Kotlin Coroutines
- **Jetpack 组件**：Navigation、ViewModel、LiveData、Room、ViewBinding / DataBinding
- **网络与解析**：Retrofit 2、OkHttp、Gson
- **媒体与交互**：Glide、ZoomImage、uCrop、SmartRefreshLayout、Lottie
- **本地存储与稳定性**：MMKV、Firebase Analytics / Crashlytics

## 问题反馈与参与贡献

如在使用过程中遇到问题或有功能建议，欢迎通过 [GitHub Issues](https://github.com/CeuiLiSA/Pixiv-Clover/issues) 提交反馈。为便于排查，建议附带设备型号、Android 系统版本、应用版本号及详细的复现步骤。同时也欢迎提交 Pull Request 共同完善项目。

## 免责声明

- 本项目为非官方第三方 Pixiv 客户端，与 pixiv Inc. 无任何隶属或合作关系。
- 应用内展示的所有插画、漫画、小说及其他作品的版权均归原作者及 pixiv 所有，请尊重创作者权益，勿将作品用于任何未经授权的用途。
- 使用本应用时请遵守 Pixiv 的[服务条款](https://policies.pixiv.net/en.html)及相关法律法规。
