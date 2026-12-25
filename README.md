# OFFGRID
Build on a PC (JDK 17, Android SDK 34, Gradle 8.9), from this folder:

    gradle assembleRelease
    cp app/build/outputs/apk/release/app-release.apk OFFGRID.apk

Or open the folder in Android Studio and use Build > Generate Signed App Bundle / APK
with a signing key of your own.

This repository has no signing key. GitHub Actions makes a temporary one for each build, so uninstall the old app before installing a newer build.

## Limits
- Links work while the app process is alive (no background service).
- Messages are encrypted in transit (ECDH P-256 + AES-GCM), with no forward secrecy.
- History and the private key sit unencrypted in the app's private storage.
- Names are not verified: compare safety IDs in person.
- Relayed messages expire after 24 hours, hop limit 8.
