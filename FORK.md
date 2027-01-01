# About this fork

This is a personal build of [Nuvio TV](https://github.com/NuvioMedia/NuvioTV). It installs beside
the official app under its own name, "Nuvio Skip" (`com.melba7.nuviotv`), and is not made or
supported by the Nuvio team.

## What is different

- In reality shows, the opening recap and the previews around ad breaks are found from the
  subtitles and the pictures, and skipped. The trailer that a new season or a reunion opens with
  is shown. The switch is in Settings > Playback, "Skip Recaps and Previews".
- What that finds and skips is noted in a file on the device, to check an evening of watching by
  (`Android/data/com.melba7.nuviotv/files/recap-skip-diary/diary.txt`). It is sent nowhere.
- A link that is slow to answer is given more time and asked again on the side, where the player
  would otherwise start over every 15 seconds.
- Where an add-on sends a short clip that asks to wait, as a debrid service still has to download the
  video, the link is asked again until it leads to the video, which then starts by itself. After about
  half a minute other copies are asked for as well (first those that are ready, then those that the
  most people share, of the same resolution), and the first one that is ready is played. OK opens the list of sources in the meantime (`waitIfNotReady`).
- Where such a link names Premiumize and its account is connected, the app asks Premiumize itself how far the
  download is, has it begin when it has not, and says on the screen how far it is or that it cannot be had. It
  asks for up to two other copies when nothing comes of the chosen one (`PremiumizeDownloads`).
- A jump to a place that is not loaded yet asks for that place itself, where it would otherwise
  wait for the whole piece of the file around it.
- Shortly before an episode ends, the next one is prepared: its link is asked for, and the index of
  the file and the place behind its recap are loaded. It then begins there at once.
- The start of the next episode is also kept on the device, and so is the place at which an episode
  is left (four of them at most, in the app's cache). They play from there while their link is still
  being asked, also after the app was closed.
- An episode that was not prepared is opened with fewer requests one after the other when the server
  takes long to answer each of them.
- While the app is off the screen, it gives the memory of the video that was loaded ahead back.
- Leaving a video, or going on to the next one, breaks the downloads that are under way off without closing
  their connections under them (`BreakableRequests.kt`). That could make the start of the next video fail and
  begin again, and close the app.
- Skipping ahead or back shows a small picture of the place above the seek bar. The pictures are made while
  the video plays, one about every ten seconds, from its own key pictures, on the processor and not in the TV's video chip. Those
  within a minute of the place that is watched are made as soon as the video appears, and where the viewer looks for a place, that
  one is made next. All others wait until enough of the video is loaded, and for a while after it had to stop. They stay in the app's
  cache (400 MB at most), so they are there at once the next time. The switch is in Settings > Playback, "Pictures While
  Skipping Ahead". See `core/seek` and `native/seekpictures`.
- A left or right key that is held begins slowly and gets faster without steps, and lets go at the picture that was shown.
- Home starts with two extra rows below Continue Watching, "Top 10 Shows" and "Top 10 Movies". They
  merge the Top 10 lists of the streaming services already on Home (`core/topten`), weighed by how
  big each service is, by the weekly views Netflix publishes, by Nielsen's weekly lists,
  for shows most of all by how many homes streamed them in the last week, from the daily list behind
  [Samba TV's chart](https://samba.tv/top_ten) (its printed weekly chart when that cannot be read),
  by how much each title's Wikipedia page is read in the US and, for shows, by how many hours of episodes
  there are to watch ([Cinemeta](https://v3-cinemeta.strem.io), the app's show database).
  Children's shows are left out. Nielsen's lists and Samba TV's chart are read from
  `app/src/main/assets/top_ten_nielsen.json` on `dev`; they are updated every week, without a
  release. The numbers in `StreamingServiceSizes.kt` and `NetflixViews.kt` are reviewed every
  quarter.
- "Links" on the search screen looks for links with words of your own. It asks a [Jackett](https://github.com/Jackett/Jackett)
  on your home network, which has the sites that you set up there; the app names none and comes with none. It looks for
  that server by itself, or takes its address. What Premiumize has already comes first and plays at once; anything else it
  downloads first, with the percentage on the screen. See `core/links` and `ui/screens/links`.
- Updates come from this repository's releases, and "Install updates automatically" is on from
  the start.

## How updates reach the TV

1. Every push to `dev` runs `.github/workflows/fork-release.yml`. It tests, builds and signs the
   app, then publishes it as release `v100.0.<run number>`.
2. The app looks for a new release when it opens and every 12 hours, and downloads it in the
   background.
3. The update installs once nobody uses the app: two minutes after the TV was switched off, or while
   the TV is on, 30 minutes after the app was left or closed. Opening the app in between puts it off,
   and so does a video that is still open while the TV is on. A job for when the TV is idle is the
   fallback. Android does not open an app while it installs it, which takes up to a minute, and says
   nothing about that; hence the long wait. This needs Android 12 or later, and the "Install unknown apps" permission for Nuvio
   Skip. The app shows no note about it then, unless it has been outdated for three days.
   Closing that note only puts it away; the update still installs. Looking for updates in the
   settings offers one at once. The diary has a line for each of these steps.

Some TVs, those of TCL among them, close apps for lack of memory, never start one by themselves, and
have no network for apps while they are off. So both the download and the install need the app to be
running: the download happens while the TV is on, and the install when the app is no longer used.

## Things to leave alone

- Do not rename or recreate `fork-release.yml`. Its run number is the app's version, so a new file
  would start again at 1 and the TV would treat every build as older.
- Always sign with the same key. Android refuses an update signed with another one.
