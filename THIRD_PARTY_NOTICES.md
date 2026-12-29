# Third-Party Notices

## Space Grotesk (demo only)

Copyright 2020 The Space Grotesk Project Authors.
The demo bundles the [Medium and Bold fonts](https://github.com/floriankarsten/space-grotesk)
under the [SIL Open Font License 1.1](composeApp/src/commonMain/composeResources/files/SpaceGrotesk-OFL.txt).

## AndroidX Media3 1.11.1

The streaming adapter and Android demo link Media3 as a dependency, including
its ExoPlayer, HLS, DASH, and UI modules. Media3 is provided by the Android Open
Source Project under the Apache License, Version 2.0.

- Source: https://github.com/androidx/media/tree/1.11.1
- License: https://github.com/androidx/media/blob/1.11.1/LICENSE
- Bundled license: `netq-streaming/src/androidMain/assets/netq-notices/LICENSE-media3.txt`

NetQ uses Media3's public extension interfaces. Its shared streaming policy is
new repository code, not a copied Media3 adaptive-selection implementation.
Dependency-transitive components retain their respective licenses.

## SLF4J 1.7.36

The Android demo uses SLF4J's API through Ktor and supplies the no-op backend
(`org.slf4j:slf4j-nop:1.7.36`). SLF4J is distributed under the MIT license.
Neither NetQ monitor forces a logging backend on consuming applications.

- Source: https://github.com/qos-ch/slf4j/tree/v_1.7.36
- License: https://github.com/qos-ch/slf4j/blob/v_1.7.36/LICENSE.txt
- Bundled license: `composeApp/src/androidMain/assets/netq-notices/LICENSE-slf4j.txt`

## Apple AVFoundation

The iOS adapter uses system AVPlayer APIs supplied by the Apple SDK. No Apple
implementation source is copied or redistributed. AVPlayer supports native HLS;
the bitrate preference is advisory and is not an exact rendition override.

## Demo Media

The demo references publicly hosted Shaka sample manifests at
`https://storage.googleapis.com/shaka-demo-assets/`. Media is streamed from its
host, not bundled in the SDK/APK. These are examples, not a CDN service guarantee.
Use your own authorized media/CDN for production and repeatable measurements.

## Evaluated, Not Incorporated

libdash is a C++ DASH-access library licensed LGPL-2.1-or-later, not a complete
player or ready-made adaptation controller. No libdash, GPAC, FFmpeg, or Shaka
Player implementation source has been copied into this repository.

- https://github.com/bitmovin/libdash
- https://dashif.org/tools/sample/

Facebook's archived network-connection-class was studied as an external reference
at commit 7282817fcf890c9ace568d0cc260e51c83954d7a. The new observation/counter
integrations do not include Facebook source or depend on that project. The math
benchmark compiles its original source only from a separately supplied reference
checkout. Its BSD-style LICENSE and separate PATENTS apply to that external code;
do not treat evaluation as permission to copy it into NetQ.

- https://github.com/facebookarchive/network-connection-class
- https://github.com/facebookarchive/network-connection-class/blob/master/LICENSE
- https://github.com/facebookarchive/network-connection-class/blob/master/PATENTS

The owner has selected Apache-2.0 for NetQ; see the root `LICENSE` and `NOTICE`.
This selection does not override third-party rights. Verify the provenance of
inherited/draft material before redistributing it as part of another SDK.
