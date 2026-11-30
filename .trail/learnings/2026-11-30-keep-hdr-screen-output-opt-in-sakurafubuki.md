---
title: Keep HDR screen output opt-in to avoid unexpected subtitle color changes
author: SakuraFubuki
date: 2026-11-30
branch: master
id: l-1e7d7c9a
scope: repo
status: active
src: agent
---

## Decided
Keep the fork's HDR screen output disabled by default. The user confirmed that disabling HDR restored ASS subtitle colors after the upstream update, then explicitly requested an opt-in default. Preserve saved user choices and the existing mode selection when HDR is explicitly enabled.

In the code: DecoderPreferences.hdrScreenOutput uses false as the default for hdr_screen_output. Both MPVView.initOptions and PlayerViewModel.initialHdrScreenMode gate HDR modes on that boolean. The selected/last mode can retain LINEAR_PASSTHROUGH as the mode to use when the user enables HDR. Upstream d9bbe4fe changed the boolean default to true; do not silently reintroduce that default during subsequent merges.

## Tried and ruled out
Do not force every existing installation off or clear saved HDR preferences: the request concerns the default. No library downgrade or font override is needed to implement it. The user's HDR-off comparison identifies the HDR-enabled path as the trigger, without proving a particular shader or native renderer defect.

## Watch out
HDR is toggled with a short press on HDR 屏幕输出 in the playback screen's right-edge control drawer; long press selects the mode. Keep README and playback documentation consistent with the opt-in default.
