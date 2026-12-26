# mpvRx

<p>
  <img src="https://img.shields.io/badge/Platform-Android-brightgreen.svg" alt="Android" />
  <img src="https://img.shields.io/badge/License-AGPL_v3-blue.svg" alt="AGPL-3.0" />
  <a href="https://github.com/Sakura-Fubuki76/mpvRx/releases">
    <img src="https://img.shields.io/github/v/release/Sakura-Fubuki76/mpvRx.svg?logo=github&label=Release" alt="Release" />
  </a>
</p>

基于 [Riteshp2001/mpvRx](https://github.com/Riteshp2001/mpvRx) 的 Android 纯视频向二次开发版本。

## 主要改动

- **移除音乐相关功能**：删掉了音乐库、独立音频播放器、Mini Player、Navidrome、有声书、歌词、可视化、桌面小组件等。
- **WebDAV / OpenList**：以 OpenList 为主，自动识别 WebDAV 地址对应的 OpenList 服务，优先走 OpenList API（`fs/list`、`fs/get`、`fs/search`）实现分页列目录、解析直链/缩略图与服务端搜索，不支持时自动回退标准 WebDAV，并提供独立入口页。
- **WebDAV 动画库**：
  - 接入 Bangumi + TMDB 刮削，以压制组 BDRip 命名识别为主，自动归类季数和剧集，支持手动分组与刷新元数据。
  - 首页展示 Bangumi 封面，详情页展示 TMDB 海报、透明 Logo 及封面取色背景。
  - 支持随机推荐、继续观看、在看/已看/未匹配筛选、批量标记已看及演职员反查作品。
- **体验优化**：
  - 本地字幕字体软链与按需加载。
  - 进度条缩略图预览。

其余基础视频播放功能（libmpv、着色器、双字幕、手势、Jellyfin、DLNA、Cast、yt-dlp 等）与 [上游项目](https://github.com/Riteshp2001/mpvRx) 一致。

## 构建

需要 JDK 17、Android SDK 和 Git（含子模块 `libyuv`）：

```bash
git clone --recursive https://github.com/Sakura-Fubuki76/mpvRx.git
cd mpvRx
./gradlew :app:assembleStandardDebug
```

## 致谢与协议

感谢上游 [Riteshp2001/mpvRx](https://github.com/Riteshp2001/mpvRx) 及所有开源依赖（详见 [CITATION.md](CITATION.md)）。

本项目沿用 **AGPL-3.0-or-later** 协议，详见 [LICENSE](LICENSE)。
