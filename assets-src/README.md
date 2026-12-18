# Binary assets (base64)

The Tharvix Edition repo was pushed through a text-only snapshot channel, so
binary assets are stored here as base64 and restored by CI before building
(see `.github/workflows/build-apk.yml`, "Restore binary assets" step):

- `MyanmarSansPro-Regular.ttf.b64` -> `app/src/main/assets/fonts/MyanmarSansPro-Regular.ttf`
- `Padauk-Bold.ttf.b64` -> `app/src/main/assets/fonts/Padauk-Bold.ttf`
- `ic_jirocap_logo.png.b64` -> `app/src/main/res/drawable-nodpi/ic_jirocap_logo.png`
  and copied to `mipmap-xxxhdpi/ic_launcher.png` + `ic_launcher_round.png`
  (all three PNGs are byte-identical in v1.0.18).

For a local build, run the same decode commands first, or copy the original
binaries from the jirocap-android repo.
