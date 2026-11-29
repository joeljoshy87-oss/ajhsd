# GoCart Relay (`android_app`)

## Build APK via GitHub Actions
1. Push `android_app/` as its own repo (or copy `.github/workflows/build-apk.yml` to your monorepo's `.github/workflows/`).
2. Open **Actions -> Build GoCart Relay APK -> Run workflow** (or push to `main`/`master`).
3. Download the **`gocart-relay-debug`** artifact (`gocart-relay-debug.apk`) and install it on Android.

## Phone Flow
1. Tap **Upload `mobile_part.zip`** and select `mobile_part.zip`.
2. Paste the Colab Cell 3 URL (`https://...trycloudflare.com/?token=...` or `wss://...`).
3. Keep or edit the RTMP URL (`rtmp://127.0.0.1:1935/live`, optional `Cam 2 RTMP`).
4. Tap **START** to relay frames and live cart state in the background.
5. Use the 1-line command bar: `b <code>` or digits (barcode), `r` (reset), `f` (flush), `q` (stop).
