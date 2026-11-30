---
name: genupdate
description: Cut a Pixiv-Clover release — confirm versionName, draft concise Chinese changelog, push to main, tag vX.Y.Z, monitor GitHub Actions signed release build, and update GitHub release notes with SHA checksums. Use when the user invokes /genupdate or asks to "发版 / 发布新版本 / cut a release" for Pixiv-Clover. Do not trigger on mere version bumps, commits/pushes, device installs, or skill/CI edits.
---

# /genupdate — Pixiv-Clover 发版流水线

把「核对 Secrets 与版本 → 审阅精简中文日志 → 本机预检 → commit/push `main` → 打轻量 tag → 跟进 CI 自动签名出 Release → 回填日志并保留 SHA 块」跑通。每步以当前 `.github/workflows/gradle.yml` 和仓库历史为准，不凭记忆猜。

约束（项目偏好，不要违反）：
- **仓库为 `CeuiLiSA/Pixiv-Clover`**，执行前核对 `git remote -v`，不在其他仓库操作
- **直接 push 到 `main`**，不开 PR、不开 feature branch
- **`app/build.gradle` 只维护 `versionName`**；`versionCode` 由 `10000 + git rev-list HEAD --count` 自动递增，不手动改成常量（CI 必须保持 `fetch-depth: 0`）
- **轻量 tag `vX.Y.Z`（不加 `-a`）必须指向包含全部待发布改动的最终版本提交**（`chore(release): X.Y.Z`），绝不能指向更早的旧版本提交而漏掉后续功能
- **APK 命名 `PixivClover_X.Y.Z.apk`**，由 CI 自动签名构建并上传；不手动 `gh release create`，不上传本机 APK
- **发版前强制确认 GitHub Secrets 已配齐**：`CLOVER_PIXSHAFT_HMAC`、`CLOVER_KEYSTORE_B64`、`CLOVER_KEYSTORE_PASSWORD`、`CLOVER_KEY_ALIAS`、`CLOVER_KEY_PASSWORD`；缺失则直接中止
- **更新日志必须精简**——三段 `新功能 / 重要修复 / 其它`，每条一句中文短句，**默认先给用户审阅再推标签**

## 流程

### 0. 起手检查

```bash
git status --short --branch
git log --oneline -5
git remote -v
gh auth status
gh secret list --repo CeuiLiSA/Pixiv-Clover
gh release list --repo CeuiLiSA/Pixiv-Clover --limit 10 --json tagName,isDraft,isPrerelease,isLatest,publishedAt
git ls-remote --tags origin
```

- 确认 5 个必填 Secret 齐全且 `.github/workflows/gradle.yml` 存在；缺任一 Secret 立即停下提示。
- 排除 draft 与 prerelease，取上一正式 release 的 `tagName` 作为 `$PREV`（历史 `0.0.6` 无 `v` 前缀，以实际 `tagName` 为准）。
- 目标版本优先级：用户指定版本 > `app/build.gradle` 里已改好且尚未发布的 `versionName` > 上一正式版递增 patch。不要重复加号；有冲突先问用户。
- 仅纳入本次授权发布的改动；绝不提交 `keystore.properties`、`*.jks`、`local.properties` 或构建产物，不覆盖其他会话的本地改动。

### 1. 生成精简更新日志 & 本机预检

结合 `git log $PREV..HEAD` 与实际 diff（含本次授权纳入的本地改动），归为三段：

- **新功能** — 用户可感知的新能力和入口
- **重要修复** — 崩溃、内存、数据、隐私/安全合规、兼容性等问题
- **其它** — UI、文案、交互轻量调整

精简原则（**核心规范，严格遵守**）：
- 一条 = 一句中文短句，不带 commit hash、issue 编号或文件名
- 同主题多 commit 合并成一条；空分类省略
- 纯 `refactor` / `docs` / `chore` 不写（按实际用户影响判断，不只看提交前缀）
- 不堆 emoji、形容词，不写"全面优化""大幅改进"等空话
- 总长度一屏读完，不把 `git log` 原样贴进去

示例：

```markdown
v0.2.0 更新日志

新功能
- 支持按标签、作者和作品进行本地屏蔽及管理
- 插画和小说热度页支持借号搜索与共享缓存

重要修复
- 适配 Android 16 (API 36) 与 16 KB 内存页大小要求
- 修复 WebView 不受信任证书校验问题
- 修复部分弹窗无法通过返回键关闭

其它
- 调整部分页面交互与文案细节
```

将草稿写入临时文件（保留真实换行），把版本号、预计 `versionCode`、改动范围和日志草稿先展示给用户确认。**默认等用户过完草稿再推 tag**（用户已批准或明确授权免确认直发除外）。

同步用 JDK 17 完成本机预检（若默认 `JAVA_HOME` 为 JBR 25 会触发 Gradle 配置失败）：

```bash
export JAVA_HOME="/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
./gradlew :app:testDebugUnitTest :annotations:test :processor:test
./gradlew :app:lintDebug
./gradlew :app:lintVitalRelease
```

遇到 `NewApi`（`minSdk 23`）等 lint Error 修根因，不塞 baseline 隐藏错误。

### 2. Commit + push `main` + 打标签

先提交授权的功能改动，再处理最终版本提交：
- `versionName` 尚未修改：改 `app/build.gradle` 后提交 `chore(release): X.Y.Z`
- `HEAD` 已是完整版本提交：直接复用
- `versionName` 早已改好但后面又进了新功能提交：补最终发布点提交（`git commit --allow-empty -m "chore(release): X.Y.Z"`），确保标签覆盖全部改动

记录最终提交为 `$VERSION_SHA`，推送 `main` 并核对远端 SHA，再推轻量标签：

```bash
git push origin main
TAG="vX.Y.Z"
git tag "$TAG" "$VERSION_SHA"
git push origin "refs/tags/$TAG"
```

### 3. 跟进 CI 运行

`v*.*.*` 标签会触发 `.github/workflows/gradle.yml`：校验 tag 与 `versionName`、校验 5 个 Secret（及可选 `CLOVER_PIXSHAFT_HMAC_SHA256` 指纹）、跑单测和 lint、签名打包 `PixivClover_X.Y.Z.apk`、校验签名与非空 `BuildConfig.PIXSHAFT_HMAC`、计算 SHA-1/SHA-256 并创建公开 Release。

```bash
gh run list --repo CeuiLiSA/Pixiv-Clover --workflow gradle.yml --event push --commit "$VERSION_SHA" --limit 10 --json databaseId,headSha,headBranch,event,status,conclusion,url
gh run view "$RUN_ID" --repo CeuiLiSA/Pixiv-Clover --json status,conclusion,headSha,jobs,url
```

- 必须匹配 `headBranch == $TAG` 的运行，不要错看同 SHA 的 `main` 分支运行。
- **不轻信 `gh run watch` 退出码**，必须看 `gh run view` 所有 job/step 的最终 `conclusion`，并核验构建 SHA 与 `$VERSION_SHA` 一致。
- **失败恢复**：
  - 临时网络/runner 失败：重跑失败 job。
  - 代码/测试/lint 失败：修复并验证后推到 `main`；**仅当该 tag 尚未创建任何 release（含草稿）和附件、旧 run 已结束且重发已获授权时**，用带旧 SHA 校验的方式更新 tag 重跑。
  - 若 release 或附件已建出，绝不擅自移 tag、delete-recreate release（会丢下载计数）或替换 APK，说明影响后请用户确认。

### 4. 回填更新日志并终验

```bash
gh release view "$TAG" --repo CeuiLiSA/Pixiv-Clover --json url,body,assets,isDraft,isPrerelease,tagName
```

把已确认的中文更新日志与 **本次 CI 生成的 SHA-1 / SHA-256 校验块** 合并写入 `$NOTES_FILE`，执行：

```bash
gh release edit "$TAG" --repo CeuiLiSA/Pixiv-Clover --latest --notes-file "$NOTES_FILE"
```

确认：远端 tag == `$VERSION_SHA`、CI 全部必要检查通过、release 为公开且标记 `latest`、附件 `PixivClover_X.Y.Z.apk` 及 SHA 块完整。最后给出 **Release 页面、APK 下载、Tag** 三个链接，并如实交代任何未提交改动或遗留问题。

## 常见 trap

- **本机 JDK 版本**：Android Studio JBR 25 会让 Gradle 8.11.1 + Kotlin 2.1.20 报配置错误，本机跑 `./gradlew` 需显式指定 JDK 17。
- **`minSdk 23` 的 `NewApi`**：`:app:lintDebug` 会拦 API 24+ 调用（如 `ConcurrentHashMap.newKeySet()`），修成 API 23 兼容实现，不塞 baseline。
- **`versionCode` 依赖完整 git 历史**：CI 必须保持 `fetch-depth: 0`，否则 `git rev-list HEAD --count` 只返回 1。
- **`CLOVER_PIXSHAFT_HMAC` 缺失**：不注入时 `BuildConfig.PIXSHAFT_HMAC` 为空，非会员借号搜索静默降级为热度预览；CI 已在发版路径强制拦截。
- **GitHub release 已存在**：一律用 `gh release edit` 改正文，绝不删除重建（避免丢失 `download_count`）。
