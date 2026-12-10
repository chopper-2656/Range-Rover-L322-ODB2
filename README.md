# Range Rover L322 (2003 - 2005) OBD2 (Android)

The Range Rover OBD2 dashboard (2004 L322, 4.4 V8) as an Android app.

- The dashboard itself is `app/src/main/assets/index.html`. It's the same page as the web version and still works in a browser.
- In the app, Bluetooth is handled natively (`BtLink.java`), so both classic (PIN-paired) and Bluetooth LE ELM327 adapters work.
- Every push to `main` builds a signed APK with GitHub Actions and publishes it as the **latest** release.

## Installing

1. On the Android phone, open this repo's **Releases → latest** and download the `.apk`.
2. Open it. If Android asks, allow installs from your browser or Files app.
3. Later builds install over the top as updates, because they're all signed with the same key (`app/signing.keystore`).
