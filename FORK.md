# About this fork

This is a personal build of [Nuvio TV](https://github.com/NuvioMedia/NuvioTV). It installs beside
the official app under its own name, "Nuvio Skip" (`com.melba7.nuviotv`), and is not made or
supported by the Nuvio team.

## What is different

- In reality shows, the opening recap and the previews around ad breaks are found from the
  subtitles and the pictures, and skipped. The switch is in Settings > Playback, "Skip Recaps and
  Previews".
- What that finds and skips is noted in a file on the device, to check an evening of watching by
  (`Android/data/com.melba7.nuviotv/files/recap-skip-diary/diary.txt`). It is sent nowhere.
- A link that is slow to answer is given more time and asked again on the side, where the player
  would otherwise start over every 15 seconds.
- A jump to a place that is not loaded yet asks for that place itself, where it would otherwise
  wait for the whole piece of the file around it.
- Shortly before an episode ends, the next one is prepared: its link is asked for, and the index of
  the file and the place behind its recap are loaded. It then begins there at once.
- While the app is off the screen, it gives the memory of the video that was loaded ahead back.
- Home starts with two extra rows below Continue Watching, "Top 10 Shows" and "Top 10 Movies". They
  merge the Top 10 lists of the streaming services already on Home (`core/topten`), weighed by how
  big each service is, by the weekly views Netflix publishes, by Nielsen's weekly lists
  and by how much each title's Wikipedia page is read in the US.
  Children's shows are left out. Nielsen's lists are read from
  `app/src/main/assets/top_ten_nielsen.json` on `dev`; they are updated every week, without a
  release. The numbers in `StreamingServiceSizes.kt` and `NetflixViews.kt` are reviewed every
  quarter.
- Updates come from this repository's releases, and "Install updates automatically" is on from
  the start.

## How updates reach the TV

1. Every push to `dev` runs `.github/workflows/fork-release.yml`. It tests, builds and signs the
   app, then publishes it as release `v100.0.<run number>`.
2. The app looks for a new release when it opens and every 12 hours, and downloads it in the
   background.
3. The update installs once the TV has been idle for a while. This needs Android 12 or later, and
   the "Install unknown apps" permission for Nuvio Skip. The app shows no note about it then, unless
   it has been outdated for three days. Closing that note only puts it away; the update still
   installs. Looking for updates in the settings offers one at once. The diary has a line for each
   of these steps.

## Things to leave alone

- Do not rename or recreate `fork-release.yml`. Its run number is the app's version, so a new file
  would start again at 1 and the TV would treat every build as older.
- Always sign with the same key. Android refuses an update signed with another one.
