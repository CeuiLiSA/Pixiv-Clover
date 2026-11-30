# Pixiv-Clover

## 借号搜索

插画和小说的「热度」页使用 `pixiv-premium-session` 管理借号、续期和翻页。会员用自己的 Pixiv 账号搜索。非会员在借号服务关闭、额度用完或借不到账号时会看到热度预览。

借号首屏和翻页优先使用 Pixshaft 与 Shaft 共享的服务端缓存。不限日期的热度搜索遵循 Shaft 的缓存有效期，实际命中由 Pixshaft 判断。未命中时才请求 Pixiv，并用服务端的回填凭证保存公开结果。缓存命中按 Pixshaft 的配额规则计费。

受信任的构建可通过 Gradle 属性或环境变量 `CLOVER_PIXSHAFT_HMAC` 提供 Pixshaft 服务维护者授权的签名密钥。配置后的 APK 会包含该密钥，应仅用于受信任的分发范围。未配置的构建默认使用热度预览。
