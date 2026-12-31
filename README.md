# Aniwa

A small Android camera that takes clearer photos on ordinary phones. *Aniwa* means "eye" in Twi.

Press the shutter once and Aniwa locks focus, takes up to eight quick frames, keeps the sharp ones, lines them up and merges them into one photo. Merging removes grain without smearing detail, so each frame can use a faster shutter, which reduces blur from shaky hands.

## What it does

| Mode | What happens |
| --- | --- |
| Photo | Up to 8 frames merged, with automatic HDR and automatic night |
| Night | Up to 10 longer frames for dark places |
| Portrait | Blurs the background and adds studio, natural, side, stage or golden light, on the phone itself |
| Video | Up to 1080p at 30 frames a second |
| Pro | ISO, shutter, focus, white balance and brightness |
| Rescue | Improves a photo already in the gallery |

4K photos, six looks, before and after comparison with full-detail zoom, grid and level, timer, and a camera checker that shows what the phone allows. No ads, no account, no internet permission.

## How it is built

- `app/src/main/cpp/engine.cpp`: the photo engine in C++. Sharp frame selection, tile-based alignment, motion-aware merging, grain removal, local tone mapping, lens-blur removal (measured from each photo) and relighting that leaves skin colour alone.
- `Cam.kt`: Camera2 control. It steps down to simpler capture methods when a phone refuses the best one.
- `Develop.kt`: turns a burst into a saved photo.
- `MainActivity.kt`, `Views.kt`: the screens, drawn without extra UI libraries to stay small.
- `engine-test/`: runs the engine on simulated hard shots (dim, shaken, moving, night).
- `ci/phone_test.py`: uses the app on virtual phones with Android 10 and 14 after every change.

The merging idea follows published research on burst photography, mainly Hasinoff et al., "Burst photography for high dynamic range and low-light imaging on mobile cameras" (2016). The code here was written from scratch.

## Limits

Software can't replace a bigger sensor or lens. Aniwa can't restore detail the lens never caught, and fast movement in the dark can still blur.

Test photos: coffee and astronaut (NASA) from scikit-image's sample data.
