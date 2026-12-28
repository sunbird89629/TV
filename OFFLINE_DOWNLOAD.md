# 手机版剧集离线下载

首版只在 FongMi 内播放，不导出文件。支持无 DRM 的 HTTP(S) MP4 和 HLS 点播。下载数据保存在应用私有目录，不占用播放器预加载缓存。离线播放器只读取已下载的数据，不访问网络。

## 模块边界

下载功能全部位于独立 Gradle 模块 `download/`（Android library，namespace `com.fongmi.download`）。只有手机版 flavor 依赖它：`app/build.gradle` 的 `mobileImplementation project(':download')`。

- 引擎：`OfflineDownloads`（media3 DownloadManager、缓存、续传与移除）、`OfflineDownloaderFactory`、`OfflineKeys`、`OfflineMedia`、`OfflineRequestData`、`OfflinePendingStore`。
- 剧组：`OfflineSeriesStore`（持久化状态）、`OfflineSeriesDownloads`（批量准备、暂停、继续、重试）。
- 判定与身份：`DownloadTarget`（下载记录 id 与剧组 id）、`SourceFacts`、`DownloadPolicy`、`DownloadPlan`、`DownloadRejection`。
- 界面与后台：`DownloadListActivity`、`OfflinePlayerActivity`、`OfflinePlaybackService`、`OfflineDownloadService`，连同布局、文案、图标与清单组件。

模块不包含站点、订阅和解析器知识。宿主通过一个端口接入：

- `SourceResolver`：`subscriptionUrl()`、`bind(siteKey)`、`matchesSource(batch, binding)`、`resolve(batch, episode)`。
- `OfflineWiring`：进程级注册点。未注册时每个待准备剧集都以 `SOURCE_CHANGED` 跳过，不发起请求。

手机版实现在 `app/src/mobile/java/com/fongmi/android/tv/download/`：

- `VodSourceResolver`：站点解析（`SiteApi`、`ParseRoute`、`TypeOneParse`）。
- `VodSourceFacts`：把播放器的 `PlaySpec` 翻译成 `SourceFacts`。
- `VodTargets`：把播放页的 `EpisodeRef` 翻译成 `DownloadTarget`。

约束：`app/src/main` 不得引用模块类型，因为 TV flavor 不依赖该模块。播放页因此只用 `EpisodeRef` 这类纯字符串记录，由手机版代码转成下载身份。注入点是 `App.onCreate` 调用的 `Product.installDownload`；TV 版为空实现。

持久化格式与模块位置无关：SharedPreferences 文件名与键、缓存目录名、下载记录 id 与剧组 id 的哈希配方、通知 channel id 和 JobScheduler job id 都保持不变，抽取模块不使已装设备的下载记录或文件失效。

## 使用

1. 播放要下载的一集。
2. 打开播放控制栏中的「下载」。核对剧集、线路和画质后确认。
3. 从首页打开「下载」。展开剧组可查看单集。分集下载页以实际下载条目数标示任务数量，纯数字分集标题不再与左侧集号重复显示。点击已完成的集可离线播放。单集右侧提供相应操作。已暂停的集（包括整剧暂停时显示的暂停集）首行显示集名或标题与暂停状态，下一行提供「继续下载」和「重新下载」：继续只恢复所选一集并保留已有进度，其他已暂停或未完成的集保持暂停；重新下载需二次确认，只清除所选集的未完成数据并从 0% 重新排队。

如果下载失败，请在下载页选择「重试」。有原始来源信息时，应用按原线路和画质重新解析。若来源信息不足，请回播放页重新下载。新媒体地址会替换旧缓存。直播、DRM、网页播放和多段拼接媒体继续显示跳过原因。

## 下载整部剧

1. 在播放详情页的选集栏选择「下载整部剧」。全屏时，从播放控制栏打开选集列表，再选择「下载整部剧」。
2. 核对线路、画质和集数，再确认。
3. 在「下载」中查看剧组的进度和任务数。点剧组可查看所有集。点「失败」只查看失败的集。
4. 用剧组卡片的按钮暂停、继续或重试。不同线路和画质分别管理。

批量只处理确认时列出的剧集，不自动下载更新的剧集。它复用同一线路和画质下的已有下载。某一集失败或不受支持时，其他剧集仍可继续准备。

批量支持无 DRM 的 HTTP(S) MP4 和 HLS 点播。当前播放的剧集如果已有匹配的媒体地址，批量可以复用。

如果在线播放选用类型 1（HTTP JSON）解析器，批量下载会在不调用播放器的情况下解析。应用保留原线路和画质，并在入队前检查返回的媒体。解析失败或超时可以重试。网页解析、其他解析器类型及需要提取器的剧集仍会跳过。

旧记录如果显示「播放结果要求解析」，请回播放页重新提交整部剧下载。下载页的「重试」不会重新处理已跳过的集。

离开播放页后，批量仍可继续准备。整剧暂停覆盖已入队和待准备的集，并在应用重启后保留。整剧暂停期间仍可单独继续或重新下载某一集；整剧暂停标志和其余集保持暂停，顶部「继续本剧」仍按原方式批量恢复。继续整剧时，单独暂停的集保持暂停。重启后，应用可用保存的来源信息恢复待准备的集。旧记录缺少来源信息，或站点无法刷新失效的直链时，请回播放页重新下载。

## 追剧

1. 在剧集播放页点击「追剧」，或在「分集下载」页右上角点击「追剧」开启（下载弹层不再提供入口）；固定每 2 小时检查一次，不提供频率选项。分集下载页的入口依赖该剧保存的来源信息，旧记录缺少来源信息时不显示。
2. 开启时保存当前剧集列表为已知快照，只自动下载之后出现的新集，不回填已有剧集。后台固定每 2 小时检查同订阅、同站点、同线路的剧集列表；检查失败不会跨来源下载。
3. 下载中心顶部有「追剧」入口，可查看状态（自动下载中 / 已是最新 / 检查失败）、立即检查或全部检查；追剧管理弹层不提供频率与自动检查开关，「取消追剧」即停止检查。
4. 「取消追剧」只删除追剧记录并停止检查，不删除已下载的剧集；删除下载或清除全部下载也不会取消追剧。
5. 自动下载复用离线下载队列，遵循「仅通过 Wi-Fi 下载」与同时下载任务数设置。下载设置中的「自动检查追剧更新」是全局开关；关闭后不再定时检查，仍可在追剧列表手动检查。

追剧记录保存在应用私有 SharedPreferences（`offline_follow_library`），只存订阅指纹与封闭失败原因码，不保存订阅 URL 或含 token 的地址。定时检查使用系统 JobScheduler 持久化周期任务，进程重启与设备重启后仍会继续。

## 锁屏与后台播放

离线播放由 `:download` 模块的 `OfflinePlaybackService`（Media3 `MediaSessionService`）持有播放器，`OfflinePlayerActivity` 只通过 `MediaController` 绑定并展示界面。播放仍然只读取已下载缓存（`OfflineDownloads.playbackFactory`），不访问网络。

1. 锁屏、按 Home 或切到后台后继续播放；通知栏和锁屏显示剧集标题与媒体控制（播放/暂停、上一集/下一集、进度条）。点击通知回到播放页当前进度，不重新开始。
2. 按返回键/返回手势离开播放页后继续后台播放。全屏时返回先退出全屏。
3. 一集播完自动播放队列中下一集已下载可播的剧集；最后一集播完停住并显示重播。
4. 从最近任务划掉 App 时停止播放并释放服务。暂停状态下播放通知仍保留，可在系统媒体控制中操作。
5. 播放器启用本地 WakeLock 与 `mediaPlayback` 前台服务，保证熄屏时 CPU 不休眠；音频焦点失焦和耳机拔出时自动暂停，恢复后继续。
6. 已下载的单部视频和分集分别保存观看进度。下载中心的封面播放按钮可续播，分集页顶部提供最近观看且尚未看完的已下载分集快捷入口。「播放全部」从首个可播放的分集开始。播完后可从头重播。重启应用后记录仍保留，删除下载会清除对应记录。
7. 竖屏和横屏都可在视频画面上向左快退、向右快进。竖屏滑动时预览目标进度，松手后跳转；横屏横向拖动的目标时间在画面顶部居中显示，拖动四分之一画面宽度约跳转 2 分钟（按有效手势区域宽度计算），松手才跳转，取消不跳转。横屏双击左侧快退 10 秒、右侧快进 10 秒。

## 构建状态

本分支基于 FongMi/TV `e296b5905`（5.9.0）。公开源码缺少 `app/libs/` 所需的定制 Media3 AAR，不能生成完整 APK。参见[上游问题 #764](https://github.com/FongMi/TV/issues/764)和[#811](https://github.com/FongMi/TV/issues/811)。公开版 Media3 不能直接替换整套播放器依赖。

2026-11-30，首次构建在 `:app:verifyMobileDebugMpvNative` 失败。随后使用 [Diaojiangjun/media `0f26ad4`](https://github.com/Diaojiangjun/media/commit/0f26ad47b3eac3f5e57d3720c5506905610bcbae) 构建 `move.txt` 中的 20 个 AAR。`move.txt`、生成的 AAR 与 `app/libs/` 均为本地构建产物，不随本仓库提交，全新检出无法据此复现；AAR 来源见上述第三方提交链接。装入 `app/libs/` 后，原生库检查和完整应用构建均通过。

用以下命令构建独立安装的测试版：

```sh
./gradlew :download:assembleDebug
./gradlew :app:assembleMobileDebug -PofflinePreview=true
```

第一条只构建下载模块，用于确认模块本身的源码与资源无误；第二条构建完整安装包。TV 版用 `./gradlew :app:assembleLeanbackDebug`，它不依赖下载模块。

测试版包名为 `com.fongmi.android.tv.offlinepreview`。本地产物为 `app/build/full-package/delivery/FongMi-5.9.0-offline-preview-arm64.apk`；`app/build/` 是本地构建目录，该 APK 不随仓库提交，全新检出中没有此文件。已核对本地 APK 的 APK Signature Scheme v2 签名、架构和离线下载组件。本地 APK 的 SHA-256 为 `561224befdf8a809782022d6daa58917f99e469fcc3b0993e0aefb3393bce373`。

这是用兼容播放器源码构建的非官方预览包，不与官方播放器等功能。该 Media3 分支未实现补帧、LibASS 原生渲染、BD-J 菜单或 ISO 磁盘缓存。上游可选运行模块仍独立于主 APK，保留原有签名检查。

## 验证范围

独立测试项目位于本地目录 `app/build/offline-verification/`（属被忽略的本地 `app/build/`，不随仓库提交）。它使用公开 Media3 1.11.1、自制 MP4/HLS 测试视频和 Android 36 模拟器。测试覆盖 MP4 暂停、重开恢复和断网续传，以及 MP4、HLS 在飞行模式下跳到片尾并播完。下载列表和离线播放界面也在飞行模式下成功打开。删除共享同一 HLS 地址的一条任务，不影响另一条任务的离线播放。该轮模拟器测试不包含完整 FongMi 应用或真实订阅源。

### 三星 Android 16 真机（2026-11-30）

设备为 `SM-S908U1`，使用同一独立测试项目。下载通过 USB 转发访问本机测试媒体。离线测试期间开启飞行模式，关闭 Wi-Fi 和移动数据，并移除 USB 媒体转发。

- MP4 暂停后强制停止测试应用。重开保留 1,310,720 字节，随后断网时保留 1,908,736 字节。恢复连接后下载完成，共 6,983,042 字节。
- MP4 和两条 HLS 任务都能在飞行模式下跳到片尾并播完。下载列表显示已完成条目。
- 删除一条 HLS 任务后，共用同一地址的另一条仍能离线播完。删除全部任务后，重开无记录，私有目录无 `.exo` 分片。
- 测试拒绝直播 HLS、DRM HLS 和缺少指定请求头的请求。下载列表不留记录。
- Android 日志确认独立离线播放器页面打开并获得焦点。UI 自动化未取得该页的有效界面快照，因此未验收该页的控件细节。片尾进度由测试播放器回调验证。

同一台设备上也安装了上述本地预览 APK，并以设备上已安装 APK 的 SHA-256 与本地产物的 SHA-256 比对，确认安装的是同一 APK。该核对只证明安装包一致；完整 FongMi 应用的订阅源解析与下载入口交互验收仍未完成。

测试后恢复原网络设置，移除 USB 转发，卸载独立测试包。以上下载与播放结果来自独立测试包，不代表完整预览包的真机交互验收；完整 FongMi 应用的订阅源解析与下载入口还未做真机验收。
