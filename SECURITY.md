# Security notes

AI Playground connects an AI Agent to an Android phone through a local or remote HTTP API and runs Agent-authored WebView applications. Treat pairing codes, long keys, relay tickets and the apps you run as sensitive.

## Please do not post

- Handshake codes, long keys (`pgk_…`), relay tickets (`PGR1.…`), `agentKey`/`phoneKey`, passwords or signing keys/keystores.
- Screenshots showing the connection page, pairing code, token, ticket or private network address.
- Real user app data or raw acceptance evidence containing device identifiers or local paths.

## Reporting

For a security or privacy issue, avoid publishing exploit details or live credentials in a public issue. Open a minimal issue asking for a private channel, or use GitHub's private vulnerability reporting if it is enabled for this repository. Include the affected version (`2.10.0 / 14`), impact, and a minimal reproduction with all secrets removed. There is no bug-bounty program.

## Scope and good practice

- Use local WLAN pairing only on a trusted network; turn off the connection when done.
- Remote access is opt-in and requires HTTPS/WSS 443 entry points. A tunnel or relay operator (or a party controlling its TLS termination) can observe forwarded API traffic; use only infrastructure you trust.
- Only install the APK from this repository's GitHub Releases or the archived artifact in `dist/ai-playground-2.10.0-release.apk` and verify its SHA-256 and signer certificate listed in the README.
- The official release signing key is not distributed. Never send its password or keystore to anyone, including in issues, logs or commits.
