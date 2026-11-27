# Podcasts

This is a podcast player app for Android that only plays podcasts. It doesn't request permissions, show ads, steal information or solicit payments — it just plays podcasts.

## Podcasts
This podcast player app supports all the core functions. It allows you to search for and maintain a collection of podcasts. It also indicates when new episodes are available.

![podcasts.png](/screenshots/podcasts.png)

## Episodes
Episodes can be played either after downloading them for offline use or by streaming them in real time.

![episodes.png](/screenshots/episodes.png)

## Playing

You can pause, resume, speed up, slow down, skip ahead 30 seconds, or rewind 15 seconds.

## Skip Ads

The "Skip Ahead" button is mainly used to skip ads. Podcast listeners are well aware that the content they enjoy is paid for by ads. However, listeners are rarely grateful for ads and tend to skip them.


This podcast app offers a "Skip Ads" button that skips to the end of an ad block. This feature is based on the observation that ad blocks are often separated by music and that the ads themselves can contain background music.


The app classifies each second of downloaded episodes as either speech or music. Once an episode's audio has been classified, the player uses that information to skip the ads. A "Skip Ads" button appears whenever the next five minutes of audio contain any music or speech with music under it.

![skipads.png](/screenshots/skipads.png)

The "Skip Ads" button is not available when podcastds are streamed. Podcasts need to be downloaded in order to classify audio.

## Build Instructions

The app can be built using Android Studio. A file named `debug.keystore` is expected in the top-level directory. Another keystore can be used by changing line
```
           storeFile = file("${rootDir}/debug.keystore")

```
in file `app/build.gradle.kts`. Alternatively, the expected keystore can be created with a command like the following:

```
keytool -genkey -v -keystore debug.keystore -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000

```
