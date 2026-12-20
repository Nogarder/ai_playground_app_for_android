# Third-Party Notices

AI Playground is licensed under the [Apache License 2.0](LICENSE). The Android APK and this repository also include or depend on the third-party components listed below. Each component remains under its own license; this summary does not replace the upstream license texts. Versions reflect the 2.10.0 dependency set (see [docs/DEPENDENCIES.md](docs/DEPENDENCIES.md) and [gradle/libs.versions.toml](gradle/libs.versions.toml)).

## Components shipped in the Android application

| Component | Version | Purpose | License / notices | Upstream |
| --- | --- | --- | --- | --- |
| AndroidX / Jetpack Compose, Material 3, Activity, Core, WebKit, Profile Installer | BOM 2025.12.00; Activity 1.12.4; Core 1.16.0; WebKit 1.18.0 and transitive versions | Android UI, lifecycle, WebView integration | Apache-2.0 | https://github.com/androidx |
| Kotlin standard library, Compose compiler and kotlinx libraries | Kotlin 2.2.21; Coroutines 1.10.2; Serialization 1.9.0 | Kotlin runtime, coroutines, JSON serialization | Apache-2.0 | https://github.com/JetBrains/kotlin ; https://github.com/Kotlin/kotlinx.coroutines ; https://github.com/Kotlin/kotlinx.serialization |
| Ktor server and client (Core, CIO, WebSockets) | 3.3.3 | Embedded HTTP server and relay client | Apache-2.0 | https://github.com/ktorio/ktor |
| JSch (`com.github.mwiede:jsch`) | 2.28.9 | SSH reverse-tunnel client | Revised BSD-style license; distribution also includes JZlib and jBCrypt notices in upstream jars | https://github.com/mwiede/jsch |
| Bouncy Castle provider (`bcprov-jdk18on`) | 1.87 | Ed25519 support used by JSch | Bouncy Castle Licence (MIT-style); see the `META-INF/LICENSE.md` distributed in the upstream jar | https://github.com/bcgit/bc-java |
| three.js | 0.187.0 | Offline 3D/WebGL rendering library | MIT — full LICENSE retained at [app/src/main/assets/libraries/three/0.187.0/LICENSE](app/src/main/assets/libraries/three/0.187.0/LICENSE) | https://github.com/mrdoob/three.js |
| Rapier3D (`@dimforge/rapier3d-compat`) | 0.21.0 | Offline 2D/3D physics (WASM embedded in JS module) | Apache-2.0 — full LICENSE retained at [app/src/main/assets/libraries/rapier3d-compat/0.21.0/LICENSE](app/src/main/assets/libraries/rapier3d-compat/0.21.0/LICENSE) | https://github.com/dimforge/rapier |

AndroidX, Kotlin, Ktor and transitive runtime dependencies may include additional license/notice files inside their published artifacts. Other reference probe components bundled in the source tree are not third-party dependencies.

## Reference relay (`relay-reference/node-relay`)

The Node.js reference relay is an auxiliary, self-hosted component and is not part of the Android APK.

| Component | Version | License | Upstream |
| --- | --- | --- | --- |
| `ws` (transitive/runtime dependency of the reference relay) | 8.23.3 (pinned in package-lock) | MIT | https://github.com/websockets/ws |

The reference relay is not operated by this project. Operators are responsible for its deployment, credentials and third-party hosting terms.

## Build tooling (not redistributed in the APK)

| Tool | Version | License |
| --- | --- | --- |
| Gradle Wrapper | 8.13 | Apache-2.0 |
| Android Gradle Plugin | 8.13.2 | Apache-2.0 |

Android SDK and JDK components are governed by their own licenses and are not bundled into the application package.

## License texts and source

- Apache License 2.0: [LICENSE](LICENSE) (and https://www.apache.org/licenses/LICENSE-2.0)
- MIT for three.js: [bundled LICENSE](app/src/main/assets/libraries/three/0.187.0/LICENSE)
- Apache-2.0 for Rapier3D: [bundled LICENSE](app/src/main/assets/libraries/rapier3d-compat/0.21.0/LICENSE)
- For JSch, JZlib/jBCrypt and the Bouncy Castle provider, consult the `META-INF/LICENSE*` files inside the corresponding upstream jars and the upstream projects above.

If you redistribute a modified APK or repository, retain the licenses/notices of the components you ship and replace any project-specific names or marks as required by applicable law.
