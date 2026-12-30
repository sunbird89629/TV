package com.fongmi.updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class GithubTest {

    private static final String DIGEST = "sha256:8b2a929a25ea8bc017546233bb67f28bee764812f7c8f32b68fc409c80689813";

    private static final String RELEASES = """
            [
              {
                "tag_name": "v8.0.10",
                "draft": false,
                "prerelease": false,
                "body": "手机版 8.0.10（versionCode 810）\\n\\n## 更新内容\\n- 离线播放器新增手势：左半屏调`亮度`，右半屏调音量\\n- 新增亮度/音量手势数值计算单测\\n\\n## 安装包\\n- `mobile-arm64_v8a.apk`：arm64-v8a 设备\\n\\n## SHA-256\\n- `mobile-arm64_v8a.apk`: 8b2a",
                "assets": [
                  {
                    "name": "mobile-arm64_v8a.apk",
                    "state": "uploaded",
                    "browser_download_url": "https://github.com/sunbird89629/TV/releases/download/v8.0.10/mobile-arm64_v8a.apk",
                    "size": 46774653,
                    "digest": "sha256:8b2a929a25ea8bc017546233bb67f28bee764812f7c8f32b68fc409c80689813"
                  }
                ]
              },
              {
                "tag_name": "v8.0.11",
                "draft": true,
                "prerelease": false,
                "assets": [
                  {
                    "name": "mobile-arm64_v8a.apk",
                    "state": "uploaded",
                    "browser_download_url": "https://example.com/draft.apk",
                    "size": 1,
                    "digest": ""
                  }
                ]
              },
              {
                "tag_name": "v8.0.12",
                "draft": false,
                "prerelease": true,
                "assets": [
                  {
                    "name": "mobile-arm64_v8a.apk",
                    "state": "uploaded",
                    "browser_download_url": "https://example.com/prerelease.apk",
                    "size": 1,
                    "digest": ""
                  }
                ]
              },
              {
                "tag_name": "v8.0.13",
                "draft": false,
                "prerelease": false,
                "assets": [
                  {
                    "name": "mobile-arm64_v8a.apk",
                    "state": "starter",
                    "browser_download_url": "https://example.com/pending.apk",
                    "size": 1,
                    "digest": ""
                  }
                ]
              },
              {
                "tag_name": "v8.0.14",
                "draft": false,
                "prerelease": false,
                "assets": [
                  {
                    "name": "mobile-armeabi_v7a.apk",
                    "state": "uploaded",
                    "browser_download_url": "https://example.com/v7a.apk",
                    "size": 1,
                    "digest": ""
                  }
                ]
              },
              {
                "tag_name": "v8.0.9",
                "draft": false,
                "prerelease": false,
                "assets": [
                  {
                    "name": "mobile-arm64_v8a.apk",
                    "state": "uploaded",
                    "browser_download_url": "https://example.com/older.apk",
                    "size": 1,
                    "digest": ""
                  }
                ]
              },
              {
                "tag_name": "not-a-version",
                "draft": false,
                "prerelease": false,
                "assets": [
                  {
                    "name": "mobile-arm64_v8a.apk",
                    "state": "uploaded",
                    "browser_download_url": "https://example.com/invalid.apk",
                    "size": 1,
                    "digest": ""
                  }
                ]
              }
            ]
            """;

    @Test
    public void selectsHighestNewerReleaseWithMatchingUploadedAsset() {
        Github.Release release = Github.findUpdate(RELEASES, "8.0.9", "mobile-arm64_v8a.apk");

        assertNotNull(release);
        assertEquals("8.0.10", release.version());
        assertEquals(46774653L, release.size());
        assertEquals(DIGEST, release.digest());
        assertEquals("https://github.com/sunbird89629/TV/releases/download/v8.0.10/mobile-arm64_v8a.apk", release.url());
        assertEquals("手机版 8.0.10（versionCode 810）", release.body().split("\\n")[0]);
    }

    @Test
    public void treatsPatchVersionsNumerically() {
        String releases = """
                [
                  {"tag_name":"v8.0.9","assets":[{"name":"mobile-arm64_v8a.apk","state":"uploaded","browser_download_url":"https://example.com/9.apk","size":1}]},
                  {"tag_name":"v8.0.10","assets":[{"name":"mobile-arm64_v8a.apk","state":"uploaded","browser_download_url":"https://example.com/10.apk","size":1}]}
                ]
                """;
        Github.Release release = Github.findUpdate(releases, "8.0.9", "mobile-arm64_v8a.apk");
        assertNotNull(release);
        assertEquals("8.0.10", release.version());
    }

    @Test
    public void returnsNullWhenCurrentVersionIsLatestOrNoAssetMatches() {
        assertNull(Github.findUpdate(RELEASES, "8.0.10", "mobile-arm64_v8a.apk"));
        assertNull(Github.findUpdate(RELEASES, "8.0.9", "leanback-arm64_v8a.apk"));
        assertNull(Github.findUpdate("[]", "8.0.9", "mobile-arm64_v8a.apk"));
    }

    @Test
    public void getNotesExtractsChangelogOnly() {
        String notes = Github.getNotes("""
                手机版 8.0.10（versionCode 810）

                ## 更新内容
                - 离线播放器新增手势：左半屏调`亮度`，右半屏调音量
                - 新增亮度/音量手势数值计算单测

                ## 安装包
                - `mobile-arm64_v8a.apk`：arm64-v8a 设备

                ## SHA-256
                - `mobile-arm64_v8a.apk`: 8b2a
                """, "mobile");

        assertEquals("• 离线播放器新增手势：左半屏调亮度，右半屏调音量\n• 新增亮度/音量手势数值计算单测", notes);
        assertFalse(notes.contains("安装包"));
        assertFalse(notes.contains("SHA-256"));
        assertFalse(notes.contains("`"));
    }

    @Test
    public void getNotesKeepsLegacyFlavorSections() {
        String body = """
                # 手機版 8.0.11
                - Android 更新
                # 電視版 8.0.11
                * TV 更新
                """;

        assertEquals("• Android 更新", Github.getNotes(body, "mobile"));
        assertEquals("• TV 更新", Github.getNotes(body, "leanback"));
    }

    @Test
    public void getNotesFallsBackToTrimmedBody() {
        assertEquals("plain notes\nsecond line", Github.getNotes("  plain notes\nsecond line  ", "mobile"));
    }

    @Test
    public void mobilePreservesMarkdownAndStopsBeforeAssets() {
        String content = "### 🚀 标题\n\n- **说明**\n  - `示例`\n\n![图](https://example.org/a.png)";
        String body = "手机版\n## 更新内容\n" + content + "\n\n## 安装包\nfile.apk\n## SHA-256\nhash";
        assertEquals(content, Github.getMobileNotes(body.replace("\n", "\r\n")));
        assertEquals("", Github.getMobileNotes("## 更新内容\n\n## SHA-256\nhash"));
        assertEquals("第一行\n第二行", Github.getMobileNotes("第一行\n第二行"));
        assertEquals("• 手机", Github.getMobileNotes("# 手機版 8\n- 手机\n# 電視版 8\n- 电视"));
    }

    @Test
    public void mobileReadsAllFourChangesFrom8016() {
        String body = """
                手机版 8.0.16（versionCode 816）

                ## 更新内容
                - 使用区间下载时，默认选到当前线路的最后一集，仍可手动修改结束集。
                - 下载中心、下载详情等页面的标题栏都能看到总下载速度，不用返回下载中心查看。
                - 下载中的分集会在进度旁显示各自的下载速度，暂停后仍保留进度。
                - 点击下载通知可打开对应任务或下载中心；点击离线播放通知可回到当前播放，保留进度和暂停状态。

                ## 安装包
                - `mobile-arm64_v8a.apk`：arm64-v8a 设备（推荐）
                - `mobile-armeabi_v7a.apk`：armeabi-v7a 设备

                ## SHA-256
                - `mobile-arm64_v8a.apk`: `8699c48c34b133098759669b1d6ba438db09ee29af070d6392cb0301b03a31a4`
                - `mobile-armeabi_v7a.apk`: `134c1c4a8adbd570d5c16b13f842d35325cdc86898b2d081303e5fc7aaae1816`
                """;
        assertEquals(body.substring(body.indexOf("- 使用区间"), body.indexOf("## 安装包")).trim(),
                Github.getMobileNotes(body));
    }
}
