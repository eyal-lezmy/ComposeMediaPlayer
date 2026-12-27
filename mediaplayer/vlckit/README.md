# MobileVLCKit (vendored)

The VLC engine behind `VlcKitVideoPlayerState`, used on iOS for the containers AVFoundation cannot open.

| | |
|---|---|
| Version | 3.7.5, built by VideoLAN on libVLC 3.0.24 (VLC commit `6de05adc`) |
| Origin | `https://download.videolan.org/pub/cocoapods/prod/MobileVLCKit-3.7.5-a213fd11-6de05adc.tar.xz` |
| SHA-256 of the archive | `a76f7a6cfcde4209b56f943e6e18400659d8a7a93ff482f8b1d059468d11e6be` |
| Size | 75 MB: one 39 MB arm64 binary for devices, one for the simulator |
| Licence | published as LGPL 2.1 or later (`COPYING.txt`); **see below** |

## What was changed

Only packaging: the armv7, armv7s and x86_64 slices and the debug symbols were removed, the two slice folders
and the xcframework's `Info.plist` renamed to match, and the binaries signed again ad hoc.

To update, download the new archive, check its SHA-256 against the podspec, then for each slice:

```bash
lipo <slice>/MobileVLCKit.framework/MobileVLCKit -thin arm64 -output t
mv t <slice>/MobileVLCKit.framework/MobileVLCKit
codesign --force -s - <slice>/MobileVLCKit.framework
```

## Licence

It must stay a **dynamic** framework: the LGPL lets the user replace the library. The application embeds it
from its own Xcode target, with "Embed & Sign".

VideoLAN publishes this binary as LGPL, but some VLC source files compiled into it carry a GPL header:
`rotate`, `mono`, `dolby`, `stream_out/rtp`, `stream_out/cycle`, `logger/syslog`, `misc/rtsp`,
`control/dummy`, and `yadif.h` in the deinterlacer. Okamp.tv accepts that knowingly: ADR 0070 in its repository.
