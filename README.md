# Music +

A full-featured music player for the [Light Phone III](https://www.thelightphone.com/) to access your self-hosted music: [Navidrome](https://www.navidrome.org/) or any other
Subsonic-API-compatible server (Gonic, Airsonic, etc.), [Jellyfin](https://jellyfin.org/), or [Plex](https://www.plex.tv/). You can also put music straight onto the phone
from the Light dashboard, with no server at all.

**Fully offline-capable.** Download any song, album, or playlist for offline listening. Favorites, playlist edits, and everything else seamlessly sync automatically the next time you're connected.

<p float="left">
  <img src="screenshots/now-playing.png" width="200" alt="Now Playing screen, showing album art, transport controls, and shuffle/repeat/favorite/lyrics toggles" />
  <img src="screenshots/queue.png" width="200" alt="Full queue screen, with the current track marked and reorder/remove controls on upcoming tracks" />
  <img src="screenshots/lyrics.png" width="200" alt="Synced lyrics screen, with the currently-sung line highlighted" />
  <img src="screenshots/albums.png" width="200" alt="Albums list, with favorite stars and a persistent mini-player" />
</p>

## Features

### Library

- Browse by **Albums**, **Artists**, or a flat **Songs** list covering every
  track in the library
- **Search** across artists, albums, and tracks
- **Favorites** — star/unstar artists, albums, and tracks independently, synced
  with the server
- **Playlists** — create, rename, delete, and reorder tracks
- **Download for offline use** — albums, playlists, and individual songs, via
  long-press
- **Offline-first lists** — when a server cannot be reached, every list puts what
  plays from the phone (downloads and songs kept from streaming) first, and the
  rest below a "Server not reachable" line
- Album art and lyrics automatically saved locally for offline use as you load them.

<p float="left">
  <img src="screenshots/home.png" width="200" alt="Main menu: Albums, Artists, Songs, Playlists, Queue, Favorites, Settings" />
  <img src="screenshots/album-detail.png" width="200" alt="Album detail screen with track list and a favorite star on the title" />
</p>

### Servers and music on the phone

- **Subsonic, Jellyfin and Plex**, several at once. Each can be turned on or off, and
  deleted (keeping or removing what you downloaded from it) from its long-press menu.
- **Plex** signs in two ways: **Link with plex.tv** (enter the 4-character code at
  plex.tv/link) or a server address plus token.
- **Light dashboard music** — songs transferred from the Light dashboard (folder `musicplus`)
  show up as Phone Only songs, with no server needed.

### Endless play

Turn on the ∞ button (Home and Now Playing) and the queue tops itself up as it runs
low: from your library, and from the server's own similar songs and similar artists'
top songs. It uses your play history (what you play a lot, and what you heard
recently), starts from an empty queue, and if the queue stops on a song whose server
is off or unreachable it carries on with songs from a server that answers.

### Long-press action menu

Long-press any track, album, or playlist for its actions: favorite, add to
queue, add to playlist, and download. Available from every list in the app —
Albums, Artists, Songs, Search, Favorites, and Playlists.

<p float="left">
  <img src="screenshots/action-menu.png" width="200" alt="Long-press action menu on a track, showing Add to favorites, Add to queue, Add to playlist, and Download" />
</p>

### Playback

- Full transport controls — play/pause, ±15s skip, next/previous track
- Playback continues when you navigate away from Now Playing or the phone locks
- **Shuffle** reshuffles the whole queue, including already-played tracks —
  turning it back off restores the exact original order
- **Repeat** — off, repeat queue, or repeat one track (shuffle and repeat-one
  are mutually exclusive; repeat-queue and shuffle can run together)
- **The queue survives an app restart** — song order, current track, position,
  and shuffle/repeat mode are all restored
- **Queue screen** — the entire queue, with per-row reorder and remove, a
  "clear queue" action that leaves the current track playing, and tap-to-jump
  to any track
- **Lyrics** — synced and current line highlighted as it plays - tap on a line to jump to that part of the song

### Everywhere else

- A persistent mini-player
- Now Playing opens by tapping the mini-player
- Servers are configurable in Settings (see above)
- Preferences: show/hide album artwork, and "Downloaded only" (every list shows
  just what is on the phone), and "Clear all local data", which also deletes the
  songs transferred from the dashboard. Haptic feedback follows LightOS's own
  setting (see the temporary workaround noted in `SETUP.md`).

## How it's built

- Kotlin + Jetpack Compose + Coroutines + MVVM, per the Light SDK's own
  conventions — see `SETUP.md` for build details.
- Networking via [Ktor](https://ktor.io/). One `MusicApi` interface with an adapter per
  server type: the open Subsonic REST API (`src/.../data/Subsonic*.kt`, any
  Subsonic-compatible server), Jellyfin, and Plex (`Plex*.kt`).
- Persistence via Room (library cache, favorites, download index, play queue,
  offline sync queue) and DataStore (server connection, preferences, playback
  resume state).
- Playback via the SDK's `LightAudio` detached-audio player — a single shared
  player instance for the app's lifetime (`PlaybackRepository` /
  `PlaybackRepositoryHolder`).

## Project layout

```
tool/lighttool.toml            tool manifest (id, permissions, capabilities)
tool/build.gradle.kts          module build file (see SETUP.md — this repo is NOT
                                independently buildable, see below)
tool/src/main/kotlin/com/musicplus/app/
  MusicPlusEntryPoint.kt        SDK entry point
  MusicPlusModels.kt            UI-facing domain models (Artist/Album/Track/...)
  MusicPlusScaffold.kt          shared top bar / mini-player / bottom bar shell
  HomeScreen.kt                 @InitialScreen — navigation hub
  PlayerScreen.kt                now playing / transport controls
  QueueScreen.kt                 full queue, reorder/remove/jump
  LyricsScreen.kt                synced/plain lyrics
  SearchScreen.kt, AlbumListScreen.kt, AlbumDetailScreen.kt,
  ArtistListScreen.kt, ArtistDetailScreen.kt, SongsListScreen.kt,
  FavoritesScreen.kt, PlaylistListScreen.kt, PlaylistDetailScreen.kt,
  PlaylistPickerScreen.kt        remaining library/browse screens
  ActionsMenuScreen.kt           shared long-press action menu
  SettingsScreen.kt, ServerSettingsScreen.kt, ServerEditScreen.kt,
  PreferencesScreen.kt           server config / app settings
  data/
    MusicApi.kt                   the interface every server type implements
    Subsonic{Client,Api,Dtos}.kt  Subsonic/Navidrome REST client
    Jellyfin*.kt, Plex*.kt        Jellyfin and Plex adapters (PlexAccount = plex.tv link)
    PhoneMusic.kt                 Light dashboard songs (Phone Only library)
    playback/Endless*.kt          endless play: when to add, which songs
    ServerConfigRepository.kt     server URL/credentials (DataStore-backed)
    SubsonicApiHolder.kt          lazy API-client resolution
    Local{Entities,Daos}.kt,
    MusicPlusDatabase.kt          Room cache
    LibraryRepository.kt          cache-then-network library access
    PlaylistRepository.kt         playlist CRUD
    DownloadRepository.kt         download queue
    PlaybackRepository.kt         wraps the SDK's audio player
    PlaybackStateRepository.kt    persisted resume state (queue index/position/mode)
    LyricsRepository.kt           synced/plain lyrics fetch
    SyncQueueRepository.kt        offline write queue + retry
    AppGraph.kt                   composition root
```

## Building this

This module is **not** independently buildable — see `SETUP.md` for why (short
version: the Light SDK isn't published as a Maven artifact yet; a tool is built as
a module inside a clone of `lightphone/light-sdk`) and the exact steps to build,
run against the SDK's emulator, and sideload onto a real device.

## License

[MIT](LICENSE). Open source, as Light's tool guidelines require.

## What leaves the device

Music + talks only to the server(s) you add (Subsonic/Navidrome-compatible, Jellyfin or Plex), with the login you gave it. The one other
address it contacts is plex.tv, and only while you use **Link with plex.tv**: to get a link code and to list the servers on your Plex account. It has no analytics, no
tracking, no advertising, no crash reporting and no update check; the on-device log exists only in debug builds. If you turn on Scrobbling,
the listens are relayed by your own server to a Last.fm/ListenBrainz account you linked there; this app never talks to those services.
