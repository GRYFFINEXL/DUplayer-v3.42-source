# DuPlayer v3.43 Release Package

This orphan branch hosts the verified binary APK, complete fixed source archive, and engineering/test reports for **DuPlayer v3.43**, keeping the source branches (`main` @ `47e4564` and `fix/duplayer-v3.43` @ `159e10ce`) clean of large binary blobs.

## Direct Downloads
- **Release APK (`49.43 MiB`, `arm64-v8a`, `versionCode=43`, `versionName=3.43`):**
  https://github.com/GRYFFINEXL/DUplayer-v3.42-source/raw/release/v3.43-artifacts/DuPlayer-v3.43-Release.apk
- **Complete Fixed Source ZIP (`43.13 MiB`, 529 entries, from commit `159e10ce`):**
  https://github.com/GRYFFINEXL/DUplayer-v3.42-source/raw/release/v3.43-artifacts/DuPlayer-v3.43-Fixed-Source.zip
- **Engineering & Build Report:**
  https://github.com/GRYFFINEXL/DUplayer-v3.42-source/blob/release/v3.43-artifacts/DuPlayer-v3.43-Engineering-Report.md
- **Test Report:**
  https://github.com/GRYFFINEXL/DUplayer-v3.42-source/blob/release/v3.43-artifacts/DuPlayer-v3.43-Test-Report.md
- **Checksums:**
  https://github.com/GRYFFINEXL/DUplayer-v3.42-source/blob/release/v3.43-artifacts/SHA256SUMS.txt

## Important Notices
1. **Signing Key:** The repository excludes the original private keystore. `DuPlayer-v3.43-Release.apk` is signed with a freshly generated ephemeral RSA-2048 release certificate (`apksigner` v2 verified, `zipalign` verified). Uninstall any prior differently-signed build before installing, or rebuild from `fix/duplayer-v3.43` using your own keystore via `DUPLAYER_STORE_FILE`, `DUPLAYER_STORE_PASSWORD`, `DUPLAYER_KEY_ALIAS`, and `DUPLAYER_KEY_PASSWORD`.
2. **Test Scope:** Automated Debug/Release JVM unit tests (149/149 each), C++ USB host unit tests (5/5), JS syntax check, clean Release build, and static APK/ZIP checks passed. Physical Android device installation, physical USB DAC hardware verification, and live-network platform tests were BLOCKED in the remote build VM — see `DuPlayer-v3.43-Test-Report.md`.
