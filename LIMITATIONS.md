# Ptilo — Open Hardware Lab: Limitations & Future-Proofing

This document is honest about what Ptilo can and cannot do today, why, and how each
limitation can be overcome — either by a future release or by the community. Nothing
here is a dead end; every item has a possible path forward.

---

## 1. NPU / vendor delegates (on-demand downloads)

### Limitation
Android does not expose the NPU to other apps. An app can only accelerate models it
loads itself, through a runtime such as LiteRT. Vendor runtimes (Qualcomm QNN, MediaTek
adapters, Google Tensor) are large and often proprietary, so they are **not bundled** in
the APK. They must be downloaded on demand from the official vendor/Google host.

### Why
- Qualcomm QNN runtime is ~81 MB compressed / ~118 MB installed for one HTP version — too
  large to ship in a ~10 MB APK, and Qualcomm's license forbids standalone redistribution.
- Arm32 devices have no published QNN support.
- The app must remain universal, not tuned to one phone.

### Current behavior
- Open packs (MediaTek, Google Tensor, LiteRT Qualcomm plugin) are Apache-2.0, under 1 MB,
  and auto-installed on 64-bit devices when "auto-install open packs" is on.
- Proprietary packs (QNN per HTP version) require an explicit tap and license
  acknowledgement; they are downloaded from Qualcomm's official Maven and SHA-256 verified.
- Without a pack, LiteRT falls back to GPU → CPU. The UI reports this honestly.
- Strict NPU probe (`ADVANCED → ACCELERATORS → TRY NPU`) disables CPU fallback so a success
  means the vendor runtime really loaded.

### Possible solutions / future work
- **Community donation:** a contributor can export an installed pack (`EXPORT ZIP`) and
  share it; another user imports it (`IMPORT PACK`) without waiting for an app release.
- **Catalog pull requests:** add a new pack to `delegate_catalog.json` (only official URLs +
  pinned SHA-256) and open a PR — no code change needed.
- **Manual HTP selection:** the SoC→HTP mapping is a best-effort guess; the UI exposes
  manual version selection for Qualcomm.
- **Offline pool:** the `exports/` directory and `file_paths.xml` support sharing `.so`
  bundles via USB/Bluetooth on air-gapped devices.

---

## 2. Browser ("No browser installed")

### Limitation
Some devices ship without a browser app. Clicking an external link (wiki, arXiv, license,
share) previously showed a cryptic failure or crashed.

### Current behavior
- All external links go through a single helper (`ExternalLinks.open`) that checks whether
  a browser can resolve the intent.
- If no browser is installed, a dialog shows the **full URL in a selectable field**, offers
  to **copy it to the clipboard**, and suggests installing any browser (Chrome, Firefox,
  etc.). The user can then open the link on another device.
- The built-in scientific browser (`SCIENTIFIC BROWSER`) works without any external browser.

### Possible solutions / future work
- Bundle a minimal offline HTML documentation set (the "open code" base HTML in
  `AI ASSISTANT / OPEN CODE`) so the app is useful with zero network and no browser.
- Let the user pick a preferred browser app via a chooser.

---

## 3. Google Drive / OAuth

### Limitation
Full Google OAuth (PKCE) requires a Google Cloud project OAuth client ID owned by the
project owner. Token-paste is the interim path.

### Current behavior
- Drive upload uses a bearer access token stored in prefs (`ohl_prefs`).
- `CloudDrive.ensureFolder()` creates the folder on first use.
- Guided login wizard (`Drive → LINK DRIVE`) avoids raw token fields for amateurs.
- SDK `ptilo.py push` supports `PTILO_DRIVE_TOKEN`.

### Possible solutions / future work
- Register a Google Cloud OAuth client ID (loopback redirect `http://localhost`) and wire
  PKCE into `GoogleAuth.kt`; token paste remains the fallback.

---

## 4. AI assistant (open code)

### Limitation
Running a large language model on-device is heavy, and wiring a specific AI provider locks
the app to that provider's terms and key format. A layperson should not have to edit code
or manage API keys by hand.

### Current behavior
- `AI ASSISTANT / OPEN CODE` lets anyone enter an API key + base URL for any
  OpenAI-compatible endpoint (OpenRouter, self-hosted, etc.). Ptilo ships no key.
- A **base HTML** section ("open code") is editable, copyable, and openable in any browser
  — no build step, no obfuscation.
- If AI is not configured, the base HTML + scientific browser remain fully usable.

### Possible solutions / future work
- Add a simple "ask" field that POSTs to the configured base URL (kept minimal so any
  endpoint works).
- Community-contributed endpoint presets (like the delegate catalog): a list of known open
  endpoints the user can pick from.

---

## 5. Architecture support (arm32 / legacy devices)

### Limitation
The app ships two APKs (`arm64-v8a`, `armeabi-v7a`). Arm32 has no QNN support, and some
vendor runtimes are 64-bit only.

### Current behavior
- `armeabi-v7a` keeps sensors, GLES compute, NNAPI, and CPU/LiteRT inference.
- NPU delegate packs are only offered for `arm64-v8a`; arm32 users get an honest message.
- The catalog is downloadable, so a legacy device can get new architecture support without
  an app update ("if someone donates the architecture support to the pool").

---

## 6. API 21–23 (Android 5/6)

### Limitation
LiteRT 2.x declares minSdk 24. Ptilo keeps minSdk 21 so old phones still work.

### Current behavior
- LiteRT calls are gated behind `Build.VERSION.SDK_INT >= 24` and reflection; missing
  classes report "not available" instead of crashing.
- Sensors, GLES compute, and NNAPI paths still work on API 21–23.
- `tools:overrideLibrary` covers the LiteRT/lifecycle libraries at build time.

---

## 8. Known Issues (untested on real hardware)

| Issue | Why | Possible solution |
|-------|-----|-------------------|
| Mesh online relay (port 47822, OP_RELAY_FORWARD 0x45) not tested on real devices | No adb/root access in build environment; must rely on correct wiring | Test with two devices on different networks; verify relay forwards OHWL v2 frames correctly |
| NPU execution cannot be verified on real hardware | Build environment has no physical Android device | Rely on correct wiring + honest capability reporting; user feedback via Telegram |
| Google OAuth PKCE requires project-owner Cloud client ID | No Google Cloud project configured | Token-paste remains interim; register OAuth client ID for full flow |
| QAIRT-only `libQnnIr.so`/`libQnnSaver.so` unavailable from Maven | Not published to public Maven repositories | Full Qualcomm JIT may require user-supplied QAIRT import; NPU load may fall back |
| HTP version mapping from SoC is approximate | Vendors do not expose HTP generation as a property | Manual HTP version selection exposed in UI; wrong guess falls back to GPU/CPU |
| Qualcomm HTP v85 ("Snapdragon 8 Elite Gen 5") is forward-looking | May not exist on released hardware yet | UI allows manual version selection; probe will fail gracefully |

---

## 7. Verification & trust

### Limitation
NPU execution cannot be verified on real hardware from the build environment; the app
relies on correct wiring + honest capability reporting.

### Current behavior
- Every downloaded artifact is pinned by SHA-256 and checked before extraction.
- Downloads are restricted to an allowlist of official hosts
  (`dl.google.com`, `repo1.maven.org`, `github.com`, `raw.githubusercontent.com`,
  `softwarecenter.qualcomm.com`).
- Nothing is installed silently; the user always confirms.
- Proprietary binaries are never mirrored by Ptilo.

---

## How to contribute

1. **Delegate packs:** add an entry to `tools/gen_delegate_catalog.py` (official URL +
   SHA-256), regenerate `delegate_catalog.json`, open a PR.
2. **Architecture donation:** export an installed pack and share the `.zip`; document the
   SoC it works on.
3. **Translations / themes:** edit `values-night` and `values` palettes; dark stays default.
4. **Bug reports:** include device model, SoC (from `ADVANCED → ACCELERATORS`), ABI, and
   the diagnostics line.

---

*Attribution: Gorky Abrol (ImmortalBeggar) and friends · MIT software · Telegram
https://t.me/Fellow_cultivators_chat_group*
