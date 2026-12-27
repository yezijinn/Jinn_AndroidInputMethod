# 精灵输入法

A lightweight Android IME: QWERTY & 9-key T9 full pinyin, Shuangpin (8 schemes), 9-key numpad, clipboard history, optional
dictionaries. Pinyin, clipboard and dictionaries run on-device, no server needed; APK ~3.8MB with no bundled speech data (on-demand local offline Sherpa-ONNX models supported).

English ｜ [中文](README.md)

> **Voice dictation is optional**: 9 recognition backends — on-device offline (Sherpa-ONNX, no network or key; engine
> and open streaming/offline models can be downloaded or imported), self-hosted
> [CapsWriter Offline](https://github.com/HaujetZhao/CapsWriter-Offline) (Docker), and 7 bring-your-own-key online
> services: Xunfei, OpenAI-compatible, Alibaba Bailian, Tencent Cloud, Azure, Baidu, Deepgram. None of them is required
> for the keyboard, clipboard or dictionaries.

## Features

**Pinyin keyboard (QWERTY / 9-key)**
- Full pinyin / 9-key T9 full pinyin / Shuangpin / English: 8 Shuangpin schemes (Ziranma, Xiaohe, Sogou, Microsoft, Ziguang, Zhineng ABC, Jiajia, Shoudao) stay on QWERTY with optional key hints; 9-key T9 supports syllable locking, sentence composition and frequency ranking
- 9-key numpad (from bottom bar, shared across all layouts): `+ - * / √` on the left, digits with `. 0 :` in the middle, and `⌫`, `计算` (in-place evaluator for `+ - * × / ÷ √`, decimals and parentheses), `https://`, `.com`, `@` on the right
- Character set: 5,613 common characters by default (given name / place name characters such as 囧, 淼, 喆, 昇 type straight away); "More rare characters" in Settings opens a page with two tiers — level 2 (837 chars) and level 3 (2,923 chars); tier 3 requires tier 2, and toggles take effect instantly
- "Traditional Chinese only" (Settings): candidates are replaced with their traditional forms on commit (爱 → 愛, 碍 → 礙), applied instantly; learning is still stored in simplified form, shared by both modes
- Incomplete-pinyin completion (`ni m` / `nim` → 你们) and lexicon-constrained segmentation (`xuni` → `xu+ni`)
- Candidate bar: the pinyin line sits across the top (keys pressed, or optionally the expanded pinyin, e.g. `vsgo` → `zhongguo`) with candidates below; single or double row layout (in double row the pinyin bar sits between the two rows); next-word prediction (off by default); one-tap CN/EN
- Corner radius / gap / key height / bottom-bar height / bottom spacer / candidate text size / candidate spacing / transparency in Settings → Keyboard appearance (0~48dp / 0~16dp / 40~90dp / 30~99dp / 0~50dp / 14~42sp / 5~55dp / 0~100%), applied instantly while dragging; includes sink-to-bottom and even symbol grid (3×8 / 4×5 variables) toggles; the whole candidate bar grows or shrinks with the text size
- Hardware keyboard takeover (on by default): external/Bluetooth/cast keyboards type pinyin directly (`1..0` pick candidate, `-` / `=` page, `Shift+Space` toggle CN/EN, pass-through when idle)
- 32 keyboard skins (16 light, 16 dark; default Xuanzhi / Songyan) — colours and texture only, drawn entirely in code, independent of the three sliders
- Light/dark switching: follow system / light / dark / scheduled; each of the two slots keeps its own chosen skin, and the keyboard skin follows the switch
- Fuzzy pinyin (off by default): 11 optional accent equivalence groups (zh⇄z, n⇄l, en⇄eng, …); when a sound misses, its alternative readings are added as extra candidates (precise candidates stay untouched and in their original order)
- Backspace: tap deletes one char, hold keeps deleting, double-tap-then-hold also clears committed text; the ✕ on the candidate bar clears the current input
- Floating keyboard (off by default): tick hosts on the "Floating keyboard" page — only those get a draggable floating keyboard, every other app keeps the full-width bottom keyboard. Drag the top handle to move, long-press it to switch between 62% / 78% / 92% sizes, drag any corner to scale proportionally with the normal keyboard aspect ratio while keeping the full seven-key bottom row, and "back to bottom" returns to full width; portrait and landscape keep separate positions and sizes, and the host view is no longer pushed up

**Clipboard history** (embedded panel)
- Copies are auto-saved, AES-256-GCM encrypted into a private local DB readable only by this IME
- Categories All / URL / Number / Images / Favorites; dynamic numbering, tap to paste, long-press to favorite or delete; clearing asks for confirmation and keeps favorites
- Images: copied images are encrypted and stored like text; browse them as a grid in the "Images" category (favorites first) and tap to insert via `commitContent` (hosts that refuse get the image on the system clipboard plus a paste attempt). Long-press offers Move to gallery folder / Favorite / Delete, with copy and save-to-album (Android 10+) in the preview. The "All" list keeps a numbered placeholder row for images by default; the Clipboard settings page can show them inline instead, and can move a favorited image's plaintext original into the bound gallery folder. Images are excluded from every backup — export them to the album via "Images → Export all images"
- Capacity (Settings → Clipboard settings; locked read-only until "Unlock parameters", a session-level switch that is never persisted): ten parameters — history count / size (500 entries / 100 MB by default), favorite count / size soft caps, max item size (256 KB), panel page size (50), search result cap (200), image count / size / per-image size (300 / 200 MB / 20 MB); each pool keeps its own accounting and eviction, full ranges in 功能总览.md
- Top search panel: filters history as you type, tap to paste
- History manager page (from Clipboard settings): search / category filter / multi-select delete / import a .txt file line by line (duplicates skipped)

**Keyboard feedback** (Settings → "Tap sound feedback")
- Keystroke sounds: 16 recorded keyboard samples; each of the six key groups (text input / digits / symbols and punctuation / delete and clear / confirm key / function keys) picks one sample as its timbre; independent volume 0~100% (default 50%); "play even when muted" has its own toggle inside the page; every group can be previewed
- Vibration: off / weak / medium / strong (default medium); delete and clear use a double-pulse pattern (the only cue when muted)

**Dictionaries and learning**
- Optional packs in Settings ("Supplement phrase dictionaries"): 400K entries built in, plus three downloadable packs — level 2 900K (recommended), level 3 700K, level 4 210K (re-split 2026-10-10); loaded only when idle, IME restarts automatically after add/removal. First use of a pack builds an index cache (see the "Storage usage" page)
- Custom dictionary (two entries on one page, sharing the same text): "Import .txt" picks your own file; "Quick add" opens an editable page and saving applies immediately. One entry per line, `word  pinyin` (e.g. `黄霄雲 huang xiao yun`) — any run of spaces, full-width spaces, NBSPs or TABs works, and the text is normalized to the standard form on import/save; 8M characters / 50K entries max; packed into `custom_user.txt.xz` and merged with the built-in lexicon, IME restarts after saving. Multi-character words are **not** filtered by the rare-character tier tables (traditional and rare characters work); single characters still follow the "More rare characters" switches. The source text travels with config backup, re-edit or delete from the dictionary page
- User word frequency: remembers chosen candidates and ranks them higher; stored locally only, switchable
- Selection ledger / User dictionary (off by default): appends every candidate you actually commit from the 26-key layout as `word  pinyin` lines into a local file, as raw material for your own dictionary; append-only, and turning it off deletes the file. Enabling requires typing uppercase `OK` in the explanatory dialog. Check frequencies, export (Rime / TSV / word list) and import from Settings → "Generate user dictionary". This file is **not** carried by config backup

**Online translation** (optional, bring your own key)
- One-tap translate: **with a selection, the selected text is translated and replaced in place**; without one, text around the cursor is used (range configurable) and the translation is appended on the next line. 6th key in the function panel (removable)
- Six providers: Aliyun / Azure / Baidu / Baidu LLM / DeepL / OpenAI-compatible; the default provider and the "translation source range" (current line before cursor / whole line / everything before cursor / whole field) are set per provider
- Byte limit per provider, preset to each vendor's own limit; longer text is sent from the front, the tail is dropped
- Text actions (OpenAI-compatible only): long-press the translate key to open 8 actions — Polish / Formal / Casual / Shorten / Expand / Summary / Proofread / Reply — plus a red Back key at the end; picking one runs it and collapses the row, other providers get a hint toast instead
- Automatic direction swap (Chinese ⇄ English only for now): the source script is detected before the request; if it equals the fixed target, the direction flips to the other side; mixed text, emoji, digits and URLs keep the configured target
- Prompt presets (OpenAI-compatible): the "Restore default prompt" button offers four presets — Default / Casual chat / Formal work / Code — which fill the system and user boxes
- Credentials are encrypted with the Android Keystore; credential pages block screenshots; copied keys are wiped from clipboard history

**Config backup** (Settings)
- Exports all settings plus word frequency (optionally clipboard history and downloaded dictionaries) into one encrypted `.jinn` file
- AES-256-GCM with a Chinese-character password (never stored); import as "restore over" or "merge data only"; contents previewed before import (time / source device / per-section counts)

**Voice dictation** (optional: on-device offline / self-hosted / 7 cloud backends)
- 9 backends in Settings → Voice to text: on-device offline (Sherpa-ONNX, no network/key needed, on-demand engine & model download/import with live progress), self-hosted CapsWriter, Xunfei, Aliyun Bailian, Tencent, Baidu, OpenAI-compatible, Azure and Deepgram (credentials encrypted, screenshot-blocked)
- Slow or blocked offline downloads: each preset tries the gh-proxy.com and ghproxy.net mirrors before the GitHub URL (with SHA-256 verification); you can also download an archive yourself and use "Import model", or point to a private-LAN `http://192.168.x.x/…` URL
- Hold the candidate-bar "Speak" key or mic to speak (tap to toggle continuous recording), release/tap to transcribe, swipe up to cancel; includes 3s voice self-test and local VAD silence detection

## Architecture

```
【On-device · no server】pinyin keyboard / clipboard panel / dictionary engine / offline ASR (Sherpa-ONNX) ← JinnIme
【Optional · 9 voice backends】Mic → MicRecorder (16kHz PCM16) → AsrClient / LocalAsrClient
                                → Offline Sherpa-ONNX / Self-hosted CapsWriter / 7 cloud providers → text
```

| Module | Responsibility |
|---|---|
| `JinnIme` | IME service: pinyin / voice modes, gestures, echo, clipboard paste |
| `PinyinEngine` / `FuzzyPinyin` | Engine: lexicon loading, candidates, Shuangpin, completion, segmentation / fuzzy-pinyin equivalence (pure functions) |
| `PinyinKeyboardView` | 26-key keyboard + candidate bar + function panels |
| `ClipboardPanelView` / `SearchPanelView` | Clipboard panel / top search panel |
| `ClipboardDb` | Clipboard history SQLite (AES-256-GCM) |
| `KeyboardLayouts` / `KeyboardSkin` | Static layout data / skins (no image assets) |
| `KeyAppearanceActivity` / `DictManagerActivity` / `SymbolOrderActivity` / `FavoriteSymbolsActivity` | Appearance / dictionaries / symbol order / favorite symbols |
| `ConfigBackup` / `ConfigBackupManager` / `ConfigCrypto` | Backup format / pack-unlock-import / crypto (JVM-testable) |
| `AsrClient` / `Diagnostics` | WebSocket client (voice only) / logs and crash capture |

## Voice server (optional, self-hosted)

| Item | Value |
|---|---|
| Host / port | Home NAS LAN address, `6016` |
| Protocol | `ws://<host>:6016`, subprotocol `binary` |
| Audio | 16kHz / mono / float32 little-endian raw samples (Base64) |
| Segmentation | `seg_duration=60`, `seg_overlap=4` |

Strictly follows the server's `core/protocol.py`: one dictation = several `is_final=false` frames plus a
trailing `is_final=true` frame with `data=""`; the server returns cumulative text, which the client
overwrite-displays and never concatenates itself.

## Build

Requirements: JDK 17, Android SDK (compileSdk 34 / minSdk 26), Gradle 8.9 (bundled wrapper).

```bash
# Unix/macOS: ./gradlew; Windows (cmd/PowerShell): .\gradlew.bat
python build_apk.py              # builds release to ./com.jinn.inputmethod.apk
python build_apk.py --install    # build & install to a connected device
python build_apk.py --clean      # clean build
./gradlew assembleDebug          # Debug (unsigned)
./gradlew assembleRelease        # unsigned unless JINN_KEYSTORE_* is provided
```

**Signing**: the repo ships no keys, and keys must not be placed inside it. Create the keystore outside
the repo, then inject it via env vars: `JINN_KEYSTORE_ROOT='<credentials>' python build_apk.py`, or pass
`JINN_KEYSTORE_FILE` / `JINN_KEYSTORE_PASSWORD` / `JINN_KEY_ALIAS` / `JINN_KEY_PASSWORD` to Gradle.

The pipeline order must not change: build → strip META-INF → `zipalign -p 4` → `apksigner` → verify
(apksigner does not align; reversing the order leaves the APK unaligned, forcing resource decompression).

## Dictionaries

Built-in (`app/src/main/assets/`, generated by `tools/dict_builder/build_dicts.py`):
- `pinyin_index.bin.xz`: phrase index, ~299K keys / 400K entries (split by descending word frequency); byte-wise binary search with on-demand decoding
- `pinyin_chars.txt.xz`: character table (9,373 chars / 10,080 readings, covering all three tiers)
- `common_chars` / `tier2_chars` / `tier3_chars`.txt.xz: the three tiers (5,613 / 837 / 2,923 chars); tiers 2 and 3 are gated by their switches
- `simp_trad.txt.xz` + `simp_trad_words.txt.xz`: character map (2,714 pairs) plus the word-level table (9,139 entries) used by "Traditional Chinese only" (word match wins, e.g. 头发 → 頭髮 not 頭發; the character map comes from OpenCC STCharacters with a hand-curated override layer; the word table holds both disambiguation and round-trip entries, and the reverse winner per traditional form is the dictionary word with the highest frequency)
- `simplify.txt.xz`: traditional→simplified character map (2,965 entries, OpenCC TSCharacters) — folds candidates back so the word-frequency / consumption / ranking keys stay simplified (without it 頭髮 only folds to 头髮)
- `pinyin_syllables.txt.xz`: full valid-syllable set (421; `lue`/`nue` kept — the shuangpin output is ue-typed)

Optional dictionaries are downloaded on demand into `filesDir/dicts/` (parts 2 / 3 / 4: 900K / 700K / 210K
entries). Builder tools: `tools/dict_builder/`.

## License and credits

GPL-3.0 (see [LICENSE](LICENSE)). The bundled lexicon and Simplified/Traditional mapping come from
rime-ice and bai-shuang (GPL-3.0), rime-wanxiang (CC BY 4.0) and jieba (MIT); because GPL-3.0 sources
are included, the project is distributed under GPL-3.0.

[iDvel/rime-ice](https://github.com/iDvel/rime-ice) ·
[amzxyz/rime-wanxiang](https://github.com/amzxyz/rime-wanxiang) ·
[fxsjy/jieba](https://github.com/fxsjy/jieba) ·
[CapsWriter Offline](https://github.com/HaujetZhao/CapsWriter-Offline) ·
[mozillazg/pypinyin](https://github.com/mozillazg/pypinyin)
