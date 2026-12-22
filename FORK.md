# About this fork

This is a personal build of [Nuvio TV](https://github.com/NuvioMedia/NuvioTV). It installs beside
the official app under its own name, "Nuvio Skip" (`com.melba7.nuviotv`), and is not made or
supported by the Nuvio team.

## What is different

- In reality shows, the opening recap and the previews around ad breaks are found from the
  subtitles and skipped. The switch is in Settings > Playback, "Skip Recaps and Previews".
- Updates come from this repository's releases, and "Install updates automatically" is on from
  the start.

## How updates reach the TV

1. Every push to `dev` runs `.github/workflows/fork-release.yml`. It tests, builds and signs the
   app, then publishes it as release `v100.0.<run number>`.
2. The app looks for a new release when it opens and every 12 hours, and downloads it in the
   background.
3. The update installs once the TV has been idle for a while. This needs Android 12 or later, and
   the "Install unknown apps" permission for Nuvio Skip.

## Things to leave alone

- Do not rename or recreate `fork-release.yml`. Its run number is the app's version, so a new file
  would start again at 1 and the TV would treat every build as older.
- Always sign with the same key. Android refuses an update signed with another one.
