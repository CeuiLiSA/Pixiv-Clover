---
name: genupdate
description: Pixiv-Clover 发版：确认版本、整理精简中文更新日志、提交到 main、打标签并跟进 GitHub Actions 自动发布 APK。用户调用 $genupdate、/genupdate，或要求为 Pixiv-Clover 发版、发布新版本时使用。单纯改版本号、commit/push、安装真机、查看日志或编辑本 skill / CI 配置，不等于要求发布 release。
---

# genupdate — Pixiv-Clover 发版

使用终端工具与 `git`、`gh` 完成 `CeuiLiSA/Pixiv-Clover` 发版。执行前先读取当前 `.github/workflows/gradle.yml`，以实际 CI 为准；不依赖特定客户端专属工具。

## 发布约定

- 仓库为 `CeuiLiSA/Pixiv-Clover`，直接推送到 `main`，不开 PR 或 feature branch。
- 版本定义在 `app/build.gradle`：
  - `versionName "X.Y.Z"` 由发布流程维护；
  - `versionCode` 由 `10000 + git rev-list HEAD --count` 自动递增，不手动写死常量；CI 必须保持 `fetch-depth: 0`。
- 使用轻量标签 `vX.Y.Z`（不加 `-a`），指向包含全部待发布改动的最终版本提交；版本提交信息通常为 `chore(release): X.Y.Z`。
- APK 命名为 `PixivClover_X.Y.Z.apk`（历史 `v0.1.0` 及以前为手工上传的 `app-release.apk`，自 CI 发版起统一新命名）。
- 推送 `v*.*.*` 标签会触发 `.github/workflows/gradle.yml`：校验 tag 与 `versionName` 一致、校验 `CLOVER_PIXSHAFT_HMAC` 及签名 Secrets 齐全、跑单测与 Android Lint、编译签名 release APK、计算 SHA-1 / SHA-256、创建公开 release 并上传 APK。正常流程不手动 `gh release create`，不上传本机打包的 APK。
- 正式发版强制要求仓库已配置 `CLOVER_PIXSHAFT_HMAC`（避免正式包借号搜索静默降级为热度预览）与签名 Secrets（`CLOVER_KEYSTORE_B64`、`CLOVER_KEYSTORE_PASSWORD`、`CLOVER_KEY_ALIAS`、`CLOVER_KEY_PASSWORD`）；如配置了可选仓库变量 `CLOVER_PIXSHAFT_HMAC_SHA256`，CI 会同步校验指纹。
- 更新日志精简，分为「新功能 / 重要修复 / 其它」，每条一句中文短句。

## 1. 确认仓库、Secrets、版本和发布范围

从当前工作目录或本 skill 解析后的实际仓库路径定位 `Pixiv-Clover` 根目录。确认 `origin` 对应 `CeuiLiSA/Pixiv-Clover` 后再执行命令，不在其他项目误发版。

```bash
git status --short --branch
git diff --stat
git diff --cached --stat
git ls-files --others --exclude-standard
git log --oneline -5
git remote -v
gh auth status
gh secret list --repo CeuiLiSA/Pixiv-Clover
gh release list --repo CeuiLiSA/Pixiv-Clover --limit 10 --json tagName,isDraft,isPrerelease,isLatest,publishedAt
```

逐项核对：

1. **检查 CI 与 Secrets**：读取 `.github/workflows/gradle.yml`；确认远端已存在 `.github/workflows/gradle.yml`（或包含在本次待推送提交中），并核对上述 5 个必填 Secret 已在 `CeuiLiSA/Pixiv-Clover` 配置齐全。缺失任一 Secret 时直接中止并告知缺项，不推必败标签。
2. **定位上一正式版本 `$PREV`**：从 `gh release list` 中排除草稿与预发布，读取上一正式 release 的正文和附件（注意历史标签如 `0.0.6` 可能无 `v` 前缀，以实际 `tagName` 为准）。用 `$PREV..HEAD`（含已授权纳入的本地改动）作为本次日志范围。
3. **确定目标版本 `X.Y.Z`**：优先级为「用户明确指定的版本 > 当前已改好且尚未发布的 `versionName` > 在上一正式版本上递增 patch」。沿用已完成的版本升级，不重复加号；用户意图或版本历史有冲突时先确认。
4. **控制提交范围**：默认仅提交本次发布范围内的改动。用户明确要求纳入全部 local changes 时，逐项核查已跟踪与未跟踪文件；绝不提交凭据（`keystore.properties`、`*.jks`、`*.keystore`、`local.properties`）、临时文件或构建产物，也不覆盖其他会话的修改或暂存内容。
5. **核对远端状态**：执行 `git fetch origin --tags`（或 `git ls-remote --tags origin`）确认 `main` 与远端关系和标签占用情况，不强推分支、不丢弃未知改动。若用户只要求写日志、升版本号或改本 skill，做到该范围即止，不触发发布。

## 2. 准备更新日志和本机预检

锁定本次候选改动，结合提交历史与实际 diff 撰写中文更新日志：

- **新功能**：用户可感知的新能力和入口。
- **重要修复**：崩溃、内存、数据、隐私/安全合规、兼容性等影响使用的问题。
- **其它**：UI、文案、交互的轻量调整。
- 同主题的多次提交合并为一条；没有条目的分类直接省略，不凑数量。
- 不带 commit hash、issue 编号或文件名，不堆 emoji、形容词或"全面优化""大幅改进"等空话。
- 纯 `refactor`、`docs`、`chore` 不写入日志；按实际用户影响判断，不能只看提交前缀。
- 总长度尽量一屏可读，不把 `git log` 原样贴进 release。

示例格式：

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

将完整 Markdown 写入临时 notes 文件（保留真实换行），向用户展示目标版本 `vX.Y.Z`、预计 `versionCode`、发布提交范围和更新日志草稿。

**默认先让用户审阅日志，再推送发布标签。** 当前 CI 在标签推送后会直接创建公开 release，不能把审阅放在推标签之后。若用户已批准当前草稿，或明确要求直接发布、不再确认，则沿用授权，不重复询问。若需等待审阅，先完成已授权的本机检查，并说明这是本 skill 的默认要求，附上本 `SKILL.md` 链接。

按实际改动执行本机预检（复用仍有效的结果）。若本机默认 `JAVA_HOME` 版本过高（例如 Android Studio JBR 25 与 Gradle 8.11.1 / Kotlin 2.1.20 不兼容），显式切换到 JDK 17：

```bash
export JAVA_HOME="/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
./gradlew :app:testDebugUnitTest :annotations:test :processor:test
./gradlew :app:lintDebug
./gradlew :app:lintVitalRelease
```

遇到 `NewApi`（注意 `minSdk` 为 23）等 lint 报错或编译失败，修复根因后再继续，不靠修改 baseline 隐藏错误。

## 3. 提交版本并推送标签

先提交已授权的功能改动，再完成最终版本提交：

- `versionName` 尚未升级：修改 `app/build.gradle` 的 `versionName`，提交为 `chore(release): X.Y.Z`。
- 当前 `HEAD` 已经是完整的版本提交：直接复用。
- `versionName` 早先已升级，但之后又追加了本次要发布的功能/修复提交：在这些改动之后补最终发布提交；若 `app/build.gradle` 无需再改，使用 `git commit --allow-empty -m "chore(release): X.Y.Z"` 标记发布点。绝不把标签打回旧版本提交而漏掉后续功能。

遵循仓库常规提交风格；记录最终发布提交为 `VERSION_SHA`，推送 `main` 并核对 `origin/main` 与 `VERSION_SHA` 一致。

通过 `git ls-remote --tags origin "refs/tags/$TAG"` 确认远端标签尚不存在后：

```bash
TAG="vX.Y.Z"
git tag "$TAG" "$VERSION_SHA"
git push origin "refs/tags/$TAG"
```

如果相同标签已经指向本次 `VERSION_SHA`，直接进入下一步核对已有 CI 与 release，避免重复创建。标签存在冲突时先核查远端标签、已有 release（含草稿）和 CI 状态，按下方失败恢复规则处理。

## 4. 跟进对应的 CI 运行

```bash
gh run list --repo CeuiLiSA/Pixiv-Clover --workflow gradle.yml --event push --commit "$VERSION_SHA" --limit 10 --json databaseId,headSha,headBranch,event,status,conclusion,url
gh run view "$RUN_ID" --repo CeuiLiSA/Pixiv-Clover --json status,conclusion,headSha,jobs,url
```

严格按 `event == "push"`、`headSha == $VERSION_SHA` 且 `headBranch == $TAG` 匹配本次标签构建，不要把同一 SHA 的 `main` 分支构建当成发版运行。刚推标签暂未出现 run 时短暂等待后重查；长时间等待使用后台任务或不超过 60 秒的分段查询，并及时同步关键进展。

必须逐项检查所有 job 和关键步骤的最终 `conclusion`，**不轻信命令退出码或 release 已出现**；同时从日志核验：

1. 实际构建的 `Revision` SHA 等于 `VERSION_SHA`；
2. `Validate release tag and secrets` 通过（含 `CLOVER_PIXSHAFT_HMAC` 校验）；
3. 单测、Android Lint、签名 release APK 构建与签名校验全部成功。

### 失败恢复

- runner、网络等临时失败：可有限重跑同一候选版本的失败任务。
- 确认是代码、测试或 lint 问题：先修复并完成本机验证，再提交推送到 `main`。
- 仅当该标签**没有任何 release（含草稿）或已发布附件**、旧运行已结束或取消、且修复重发属于已有授权时，才可纠正失败标签。先记录远端旧 SHA，使用带明确预期 SHA 的更新（如 `git push --force-with-lease=refs/tags/$TAG:$OLD_SHA origin "refs/tags/$TAG"` 或先核对再删建）避免覆盖并发变更，不要循环移动标签掩盖持续失败。
- 一旦已创建 release 或附件，严禁擅自移动标签、删除重建 release（会丢失下载计数）或私自替换 APK；先整理修复与重发方案，无明确授权时说明影响并请求确认。

## 5. 写入日志并验证发布结果

读取 CI 创建的 release：

```bash
gh release view "$TAG" --repo CeuiLiSA/Pixiv-Clover --json url,body,assets,isDraft,isPrerelease,tagName
```

将已确认的中文更新日志与 **本次 CI 生成的 SHA-1 / SHA-256 校验区块** 合并写入 `$NOTES_FILE`。完整保留校验内容，不用其他版本或旧本机 APK 的校验值替代。使用文件写入多行正文：

```bash
gh release edit "$TAG" --repo CeuiLiSA/Pixiv-Clover --latest --notes-file "$NOTES_FILE"
```

最后完成收尾核验：

- 远端标签 `vX.Y.Z` 指向 `VERSION_SHA`；
- CI 实际构建 SHA 与之一致，且全部必要 job 成功；
- release 为公开正式版（非 draft、非 prerelease）且标记为 `latest`；
- 附件 `PixivClover_X.Y.Z.apk` 存在且可下载，正文包含本次 CI 生成的 SHA-1 / SHA-256 校验块。
- 若 CI 未产出附件，排查对应失败步骤，绝不手动创建空 release 或私传旧包掩盖失败。

全部核验通过后，输出 **Release 页面、APK 下载、Tag** 三个链接，并如实说明仍存在的 CI 提示或工作区未提交改动。
