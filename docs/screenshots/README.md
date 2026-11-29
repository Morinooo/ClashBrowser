# Screenshots

Real captures from a running build of ClashBrowser. **Do not add fabricated,
mock-up or AI-generated screenshots.** These images are displayed on the project
README (English and Chinese), so keep them free of personal data.

## Current files

| File | Content |
|---|---|
| `home.png` | Local home page: logo, search box, empty shortcut grid with the "+" tile |
| `proxy-panel.png` | Proxy centre: core running (`mihomo v1.19.34 · mixed port 17890`), proxy switch on, Rule mode, subscription input, actions and the collapsed core log |
| `toolbox.png` | Toolbox main list: history, bookmarks, downloads, browser identity, appearance, More, About |
| `more-settings.jpg` | Toolbox → More: session restore, new-tab for pop-ups, incognito, suggestions, WebRTC, search engine, subscription info, geolocation records, reader mode |

All four were captured at 1440 px width on Android 16 and contain no
subscription URLs, node names, traffic counters or account data.

## Pending

| File | Content | Why it is missing |
|---|---|---|
| `about.png` | Toolbox → About (version + in-app changelog) | The available capture was taken on v1.16.4 and would contradict the version shown in the README/Releases. It will be added after a capture on the current release. |
| `browsing.png` | A normal page with the compact address bar | — |
| `nodes.png` | Expanded policy group with node cards and latencies | Contains node names → must be redacted before committing |
| `context-menu.png` | Long-press context menu on an image | — |
| `bookmarks.png` | Bookmark folder view | — |
| `dark-mode.png` | Dark appearance, optionally with a darkened web page | — |

## How to capture

1. Build/install the current release APK on an arm64 device.
2. Open the screen you want to capture; prefer real content.
3. **Redact** subscription URLs, node names/servers, traffic figures and any
   personal data before committing.
4. Save as PNG (or JPG for photos-like screenshots), keep width around
   1080–1440 px, then add the file here and reference it from
   `README.md` / `README.zh-CN.md`.
5. Keep the version shown on screen consistent with the latest Release —
   screenshots that display an older version number will be rejected.

## Embedding

The READMEs use an HTML table with fixed widths so the four phone screenshots
line up:

```html
| Home | Proxy centre | Toolbox | More settings |
|---|---|---|---|
| <img src="docs/screenshots/home.png" width="220"> | ... |
```
