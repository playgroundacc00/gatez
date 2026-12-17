# Gatez logo

The mark is a bold `G` whose opening is the gate, with an ivory arrow passing
through it and out the other side: one private connection carried through the
phone to wherever it needs to go.

`gatez-logo.svg` is the single source of truth. It is MIT licensed, like the
rest of the repository. Raster assets are derived from the same 1024-pixel
master:

| output | consumer |
| --- | --- |
| `docs/assets/gatez-logo.png` | README hero image |
| `apps/ios/Forwiroh/Assets.xcassets/AppIcon.appiconset/AppIcon.png` | iOS app icon |
| `apps/android/app/src/main/res/drawable-nodpi/gatez_logo.png` | Android launcher |

The master is fully opaque; iOS applies the system app-icon shape and Android
applies its launcher mask, so the mark is sized inside the safe area both
masks keep. The Android notification symbol is a separate monochrome vector
drawable.

Colours: deep teal `#013C42`, mint `#6FE3B0`, ivory `#FAF3DC`. Flat shapes
only, so the mark survives downscaling to a launcher icon.
