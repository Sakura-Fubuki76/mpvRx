---
title: Check HDR output first when ASS subtitles turn gray after an upstream update
author: SakuraFubuki
date: 2026-11-30
branch: master
id: l-af869da7
scope: repo
status: active
src: agent
---

## Decided
The user's ASS subtitles appeared uniformly gray after the upstream update, and disabling HDR screen output restored their colors. Check the effective HDR output mode first for this symptom. This confirms the HDR-enabled playback path as the trigger in this user's setup; it does not establish which renderer, shader stage, or device color-space behavior is responsible.

In the code: upstream d9bbe4fe, incorporated by b9f40d8d, changed DecoderPreferences.hdrScreenOutput from false to true and the default mode to LINEAR_PASSTHROUGH, falling back to BT_2100_PQ when the renderer cannot run native HDR output. PlayerControlsShared.kt handles HDR_MODE: short press toggles HDR, long press opens mode selection. The control is accessible through the playback screen's right-edge control drawer, labeled HDR 屏幕输出 in Chinese.

## Tried and ruled out
The recent merge did not change primary ASS override behavior, and inspection found no new forced-gray conversion in the subtitle color helper. The simultaneous mpvlib 1.1.8.8 to 1.1.8.9 upgrade was a candidate, but the user's HDR-off comparison resolved the reported symptom without changing the library. Do not claim the library is independently proven fault-free.

## Watch out
HDR enabled by default can change existing users' playback when no explicit preference was saved. This session made no runtime code changes and did not change the project's HDR defaults. The user disabled HDR as the workaround. Do not generalize this result to all devices or all HDR modes, or replace custom font handling to address this color symptom.
