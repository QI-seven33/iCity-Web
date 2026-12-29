# iCity Web（非官方 Android 外壳）

> 非官方项目，与 iCity、每日科技、Clover 及相关公司无关。本应用只是用 Android WebView 加载 <https://icity.ly> 网页版，不修改原站内容，也不接入任何私有接口。

一个尽量保持网页原貌的 iCity 网页版外壳：不重写界面，只补网页版在手机上用着别扭的地方，并收紧 WebView 的默认配置。

## 功能

- 打开 `https://icity.ly`，保留登录 Cookie / DOM Storage、图片与文件选择上传、站内跳转与站外链接分流、下载、下拉刷新与返回逻辑。
- 启动时注入轻量皮肤（`app/src/main/assets/skin.css` / `skin.js`）：整理登录页、回复昵称防遮挡、日记与回复输入框随内容自动增高、选图预览改用 blob 地址以避开 WebView 的 data URL 长度上限。
- 上传超过阈值的图片时在底部面板逐张压缩，可选输出规格并查看压缩前后大小。
- 处理站点 Turbolinks 页内换页时的加载条收尾问题；首次打开有加载条，失败时有可重试的错误页。
- WebView 加固：禁止明文流量、禁用文件访问、混合内容按兼容模式、关闭深色模式下的算法暗化、不申请定位权限并拒绝地理定位请求、渲染进程崩溃后自动恢复、Android 13+ 最近任务不显示页面快照。

## 版本

当前 `1.4.0`（versionCode 13）。`minSdk 26`、`compileSdk 37`、`targetSdk 37`，应用 ID `com.sevan.icity`。

> 1.4.0 起更换了应用 ID 与签名密钥（此前为 `com.example.icity` + 公开的 debug 密钥），**1.3.x 无法覆盖安装**，需卸载后重装；1.4.0 之后恢复正常覆盖升级。

## 构建

需要 JDK 17+、Android SDK Platform 37.0 与 Build-Tools 36.0.0。

```bash
./gradlew assembleRelease
```

产物为 `app/build/outputs/apk/release/app-release-unsigned.apk`。签名密钥不入库；本地发布按 `zipalign -p 4` → `apksigner sign` 的顺序签名。

## 发布

1. 修改 `app/build.gradle.kts` 中的 `versionCode` / `versionName`；
2. 新建 `release-notes/v<versionName>.md`（该文件会成为 Release 正文）；
3. 提交后打 tag（如 `v1.3.5`）并推送，`.github/workflows/release.yml` 会构建、签名并创建 GitHub Release，附上 APK 与 `.sha256`。

工作流需要在仓库 Secrets 中配置：

| Secret | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | 签名 keystore 文件的 base64（单行） |
| `ANDROID_KEYSTORE_PASSWORD` | keystore 密码 |
| `ANDROID_KEY_ALIAS` | 密钥别名 |
| `ANDROID_KEY_PASSWORD` | 密钥密码 |

签名密钥一旦公开分发就不要更换，否则已安装用户无法覆盖升级。

## 边界

- 只运行网页版已有的功能。App 专属功能（日记带定位、年度日历、日记影片、小纸条、Pro 会员等）不在本项目范围内；本项目不逆向私有接口，也不绕过付费或鉴权。
- 站点改版可能让皮肤或脚本失效，届时优先恢复网页原貌。
- 使用本应用产生的一切后果由使用者自行承担；请遵守 iCity 的用户协议。

## 许可

代码以 [MIT](LICENSE) 许可开源。

应用图标（黄色形象与 "icity" 字样）版权归 iCity 官方所有，在此仅作应用识别用途；如权利方要求更换，将立即替换为自制图标。
