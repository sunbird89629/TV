# FongMi 手机版离线下载

## 术语

- **线路**：同一站点内的一套剧集来源。一部剧可以有多条线路。
- **整部剧下载**：把当前线路已列出的全部剧集加入下载。同一批使用所选画质，后续更新的剧集需要再次发起下载。
- **下载剧组**：下载列表中，同一订阅、站点、剧目、线路和画质下的一组剧集。剧组显示已完成集数，每集保留自己的状态和操作。
- **download 模块**：`download/` 目录下的独立 Gradle 模块，namespace `com.fongmi.download`。只有手机版 flavor 依赖它。模块承载下载引擎、剧组、下载判定和下载界面。
- **SourceResolver 端口**：模块向宿主询问当前订阅、站点绑定和单集解析的接口。实现在 `app/src/mobile/java/com/fongmi/android/tv/download/VodSourceResolver.java`。
- **SourceFacts**：宿主对一次已解析媒体来源的中性描述。它记录地址、请求头，以及是否直播、是否 DRM、是否多段、是否为宿主自带源。`DownloadPolicy` 用它判定能否下载。
- **EpisodeRef**：播放页的剧集身份。它包含订阅、站点、剧目、线路、剧集和所选画质，也是播放器 spec 的 tag。`VodTargets` 把它转成 `DownloadTarget`。
