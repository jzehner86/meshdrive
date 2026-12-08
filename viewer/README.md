# MeshDrive log viewer

A single web page that turns MeshDrive drive logs (`.jsonl`) into a coverage map.
It runs entirely in your browser: logs you open are never uploaded anywhere.

Live at **https://jzehner86.github.io/meshdrive/** once GitHub Pages is on (see below).

## What it shows

- **Coverage squares**: the driven area in 400 m squares (200 m to 1 mile), each marked
  good, weak, no coverage or untested from discover replies and packets heard.
- **Adverts heard**: a dot where each advert was received, coloured by SNR. Big dots were
  heard straight from the node, small ones were relayed.
- Repeater positions (from their adverts), the GPS track, your marks, and a table of
  repeaters heard with their best SNR.
- Filter to one repeater, change the "good" SNR line, and copy the squares as GeoJSON
  (for Google My Maps, QGIS or Google Earth).

Open several logs at once to merge drives. `sample_drive.jsonl` is made-up data near Ames, Iowa.

## Scoring (guesses, adjust in the page)

- Good: best SNR at or above -5 dB (discover reply, using the weaker of out and back, or a
  packet heard directly from a node).
- Weak: something heard, but below that line.
- No coverage: a discover timed out and nothing at all was heard in the square.
- Untested: driven through, but no probe ran and nothing was heard.
- Time while the radio's Bluetooth link was down is left out, so it can't paint false dead zones.

## Turning on GitHub Pages (one time)

Repository **Settings > Pages > Build and deployment > Source: GitHub Actions**. The
`Deploy log viewer to GitHub Pages` workflow then publishes `viewer/` on every push to `main`
that changes it.
