# Security and privacy

## Reporting a vulnerability

For a suspected vulnerability in NetQ, use GitHub's private vulnerability
reporting option if enabled, or contact the maintainer privately through
the contact information on [Sal7one's profile](https://github.com/Sal7one).
Include the affected version, platform and a minimal reproduction with
synthetic data. Do not put credentials, private URLs, packet captures, crash
dumps or personal device information in a public issue.

## Data boundaries

- Route observation reads OS network state. It does not call a test server.
- The Android counter watcher is opt-in. Choose the scope explicitly. Whole-device
  totals include unrelated traffic. Keep telemetry local unless your app has an
  appropriate disclosure and retention policy.
- The demo's Live mode contacts GitHub. Replay runs locally. Use public data
  without a token by default. Never embed a token or a signing key in an APK.
- Keep signing properties and keystores outside the checkout. Use the
  [signing instructions](composeApp/README.md#release-apk). If a credential
  leaks, rotate it first. Deleting a file or rewriting history is not revocation.

## Verify a release

Download the APK and `SHA256SUMS` from the same release. In that directory,
run `shasum -a 256 -c SHA256SUMS` and then Android SDK Build Tools'
`apksigner verify --print-certs netq-demo-v0.3.0.apk`. Compare the signer
against a previously trusted installation or release, not just a checksum
shipped alongside the APK.

NetQ demo signing certificate SHA-256 (public fingerprint):

```text
9bcf1423bcdaf15bfbff3937f33b9fe352681b8d0d37272fa5eb263a63a47aaa
```
