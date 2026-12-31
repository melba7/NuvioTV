# The little pictures above the seek bar

`seekpictures.c` decodes one key picture of a video, makes it small, and turns its colours into those of an ordinary
screen (BT.601, BT.709, BT.2020, PQ, HLG, and Dolby Vision profile 5). `NativePictures.kt` calls it.

It decodes on the processor, with the FFmpeg that the app has for its second player already
(`libavcodec.so` and `libavutil.so` from mpv-android-lib). It is not linked to them but looks up what it needs when it is
first used. When they are missing or have another major version, `NativePictures.isLoaded` or `open` says so, and there are
just no little pictures.

The app's build does not compile anything in C, so the built libraries are in `app/src/main/jniLibs`. After a change here,
or when mpv-android-lib brings another major version of FFmpeg, build them again:

    ./build.sh <folder of the Android NDK>

It fetches the headers of the FFmpeg that mpv-android-lib was built from. They have to be those, as the layout of its
structures is taken from them; the commit is at the top of the script.
