# ProCam

Android pro-camera app (built for Galaxy S23, Android 10+).

- **Capability scan** — reads every camera's limits (ISO, shutter, focus, RAW, OIS, HW level). Tap **CAPS**.
- **AUTO PRO** — analyses every viewfinder frame (exposure, clipped highlights/shadows, backlight, colour, motion) + on-device ML scene labels, then tunes exposure, metering, white balance and picks a capture strategy:
  - Night / low light → aligned 4–8 frame stack (less noise)
  - High contrast / backlit → 4-frame HDR exposure fusion
  - Action → fast shutter (≤1/500 s)
  - Otherwise → single shot with max-quality ISP (HQ noise reduction, sharpening, lens correction, JPEG 100)
- **MANUAL** — ISO, shutter, focus, EV, white balance sliders (slide fully left = auto).
- Tap to focus/meter, long-press to reset. Volume keys = shutter.

Photos save to `DCIM/ProCam`.

## Install
Open on phone: https://github.com/cwalle123/procam/releases/latest/download/ProCam.apk → allow "install unknown apps" → install.
Every push to `main` builds a new APK via GitHub Actions.
