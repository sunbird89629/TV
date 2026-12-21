# Components declared in this module's AndroidManifest are instantiated by the framework, so R8 must
# keep their names and constructors. Everything else in the module is reached only by static calls.
-keep class com.fongmi.download.OfflineDownloadService { *; }
-keep class com.fongmi.download.DownloadListActivity { *; }
-keep class com.fongmi.download.OfflinePlayerActivity { *; }
-keep class com.fongmi.download.OfflinePlaybackService { *; }
-keep class androidx.media3.exoplayer.scheduler.PlatformScheduler$PlatformSchedulerService { *; }
