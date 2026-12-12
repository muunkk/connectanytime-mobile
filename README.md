# ConnectAnytime Mobile

One-tap Connect/Disconnect for the NYU Shanghai VPN on **iOS** and **Android**, without Cisco Secure Client.

Only a manual Connect may start a login. Automatic starts can rejoin an existing session without another Duo request. Disconnect stops automatic rejoins.

## Build and test

- [iOS](ios/README.md) uses a Swift packet tunnel, Control Center and Shortcuts. From `ios/`, run `Vendor/build-deps.sh`, configure `Config/Local.xcconfig` and run `xcodegen generate`.
- [Android](android/README.md) uses Kotlin, a VPN service, a widget and USB/hotspot sharing. From `android/`, configure the SDK, run `Vendor/build-deps.sh`, then `./gradlew assembleDebug testDebugUnitTest`.

Both apps use [the same login code](shared/oc-login.inc) and [OpenConnect fixes](shared/patches). Each app keeps its own tunnel and session handling. After changing shared patches, rebuild both apps’ libraries. Run `scripts/test-strap-cookie.sh` from **each** app directory on macOS to check login writes and saved session keys without a VPN account.

See [release instructions](docs/releasing.md) for TestFlight and GitHub Releases, and [repository history](docs/monorepo-plan.md) for the import and tag mapping. [ConnectAnytime for macOS](https://github.com/muunkk/connectanytime) drives Cisco Secure Client separately.

## Licenses

Each app's own code is MIT (see [ios/LICENSE](ios/LICENSE) and [android/LICENSE](android/LICENSE)). Both apps statically link OpenConnect (LGPL-2.1) with local patches and OpenSSL (Apache-2.0); Android additionally links libxml2 (MIT).

Not affiliated with Cisco or NYU.
