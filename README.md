# PiperOS Services

PiperOS Services is a separately installed, launcher-hidden companion service for PiperOS Tool. Release 1.0.5.PRE (versionCode 105) keeps the existing API and signer checks intact, adds an SDK-authorized Turbo Sound audio-effects endpoint, and continues brokering authenticated feature requests. Turbo Sound uses Android's public global-output audio effects where the device exposes them; unsupported DSPs are reported instead of being simulated. Its dashboard is opened from Tool Settings. The Services app targets Android 17 QPR2 (API 37.2) and supports Android 11 (API 30) and newer.

## Three linked repositories

- [PiperOS Tool Android](https://github.com/Phi574/PiperOSTool-Android) — main app, account/permission owner and trusted service host.
- [PiperOS Tool SDK](https://github.com/Phi574/SDK_PiperOS_Tool) — AAR client library and signed demo APK.
- [PiperOS Services](https://github.com/Phi574/Services_PiperOS_Tool) — this companion service APK.

The SDK app binds to this package using an explicit intent and verifies the Services signing identity. Sensitive operations are accepted only from the trusted PiperOS Tool certificate lineage. Services forwards approved work to PiperOS Tool, which keeps account data and Android permissions in the main app.

## Build

- Release APK: gradlew :services-app:assembleRelease
- Sign this product's APK with its independent v1/v2/v3/v3.1/v3.2 lineage; the script verifies and emits its V4 `.idsig` sidecar: scripts\sign-release.ps1 -ApkPath services-app\build\outputs\apk\release\services-app-release.apk

Services uses a signing identity separate from PiperOS Tool and the SDK demo. Signing properties, keystores, certificates, and lineage files stay outside Git under `%USERPROFILE%\.android\PiperOS\Services\`. Publish the APK and matching `.idsig` together; never mix sidecars from different APK builds.
