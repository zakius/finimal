# finimal design

A Jellyfin client for Android, Linux and Windows that goes straight to the library. It prefers a few extra taps over convenience features that break.

## Scope

- Android phone and tablet, portrait and landscape, and Android TV and TV boxes. Minimum API 29 (Android 10). No Google Play Services: it must run on EMUI.
- One server, several users. Username/password login; each account's token is stored.
  - Accounts: the avatar at the top right of Libraries opens the list, to switch or "Add account" (a login for the same server, whose fields are locked). At a cold start with two or more accounts, "Who's watching?" comes first; with one, it opens. Logged out with accounts left, the picker shows, never an account picked for the user.
  - A session the server ends keeps the account and its PIN; logging in again restores it. The download notification never opens over "Who's watching?".
- An account may have a PIN of 4 to 8 digits, asked when switching to it, also from the picker after a restart. Jellyfin has no login PIN, so it is ours: a salted SHA-256 beside the token, a household lock rather than security. Only the account itself sets, changes or removes it.
  - Per account: play state, the unsynced queue, lists, downloads and their queue, "keep next N", the per-series tracks, "Direct play up to", subtitle size and skip step. Per device: everything describing the hardware or the network (decoders, learned codecs, audio delay, gestures, interface, buffer, storage, metered).
  - Logging in to another server replaces every account. A failed "Add account" leaves the current one logged in.
  - Settings from before accounts move to the account that was logged in, once; its downloads too.
  - The form has the server and, beside it, the port, prefilled with Jellyfin's 8096 (`serverCandidates` in `core`). Without a scheme it tries https, then http, on that port; with 8096 left as it is, https on 443 last, for a server behind a reverse proxy. A port in the server field wins; an empty port means the scheme's default; a written scheme is tried as written. A certificate problem (untrusted, expired, wrong name) never falls back: the password would go out in clear text. It says "The server's certificate isn't trusted". Logging in again shows the saved address split back into the two fields.
  - Login stores URL, token and user in one write. The password field has Show/Hide; editing a field clears the old error.
  - Login errors say "Wrong username or password" (HTTP 401). Anything else gets the same sentence as a list that fails to load (can't reach the server, a server error with its status, or a generic message), with the raw error in small text. Can't reach the server also names the addresses tried.
- Movies and TV shows only. Other library types are hidden.
- Out of scope: background audio, picture-in-picture, Quick Connect, home rows, Next Up, Continue Watching.
- Desktop: Linux and Windows. See [Desktop](#desktop).

## TV

- The TV interface is picked on Android TV (TV UI mode) and on devices with no touchscreen, which covers boxes on a plain Android launcher. Settings → Interface overrides it (Auto, Touch, TV), for boxes that claim a touchscreen.
- One app for both: the activity is in the Android TV launcher (`LEANBACK_LAUNCHER`, a banner) and the normal one; touchscreen and leanback are not required features.
- The TV interface keeps Android TV's 48/27 dp overscan margins, shows bigger posters and hides touch-only things: the gesture settings, the fullscreen button and rotation lock.
- D-pad focus shows as a stronger highlight on rows and buttons and a border on posters. Back puts focus on the item it left. A long press on OK opens a movie's menu.
- Player keys: left and right skip by the skip step while the controls are hidden; OK plays or pauses and brings the controls up with Play focused; up and down bring them up; Back hides them first. Media keys (play/pause, fast-forward, rewind, next) work at any time. Buttons that appear on their own (Skip intro, Play next, Retry) take focus, so OK presses them.

## Stack

- Kotlin, Jetpack Compose, Media3 with the Jellyfin FFmpeg audio decoder, libass-android for ASS/SSA subtitles, jellyfin-sdk-kotlin, WorkManager.
- License GPL-3.0. Findroid (GPL-3.0) code may be copied. jellyfin-android is GPL-2.0 without "or later", so it is a reference only.
- Distribution: GitHub Actions builds one signed APK per ABI (arm64-v8a, armeabi-v7a, x86_64, x86) on each tag and attaches them to a release. Updates come through Obtainium.
- Desktop: Compose for Desktop, libmpv through JNA. Linux ships a GraalVM native image, Windows a jpackage app on the JVM. On each tag CI builds and checks the Linux Flatpak, .deb (Ubuntu 26.04, Debian 13) and .rpm (Fedora), and the Windows .msi and .zip in a full and a small flavour, and attaches them to the release.

## Desktop

- One UI for both: the screens, `Server`, `Prefs` and navigation are in the `shared` Kotlin Multiplatform module (Android and desktop JVM). Each app supplies a `Platform`: storage folders, settings store (SharedPreferences, or a JSON file under `$XDG_CONFIG_HOME`/`%APPDATA%`), the Jellyfin device identity, downloads, background housekeeping. Android-only settings rows (interface mode, touch gestures, metered networks, SD card, direct play codecs and learned codecs) hide on the desktop; it shows the buffer cache limit, audio delay, skip step, "Direct play up to" and the account.
- Each app has its own player. The desktop one embeds libmpv (JNA) and renders through mpv's software renderer into Skia bitmaps, so our Compose controls draw over the video. libmpv is never called on the UI thread: commands are async, properties arrive as observed events, frames render on their own thread. mpv renders no larger than the video's own size (1080 lines at least while subtitles show) and Skia enlarges the frame to the window on the GPU. mpv's OpenGL render API is not an option while Compose draws through Skiko: it draws with Direct3D on Windows, and offers no public way to share its OpenGL context on Linux.
- mpv decodes everything, so the desktop only transcodes when "Direct play up to" caps the height (for bandwidth).
- Streams go through the same scratch and loopback proxy as on Android, buffering to the end. No downloads on the desktop yet.
- Keyboard: Space/K play-pause, Left/Right (J/L) skip by the skip step, Up/Down volume by 5, M mute, F or double-click fullscreen, N next episode, Page Down/Up next/previous chapter, Esc leaves fullscreen, then the player. The media play/pause and next keys work too. A click plays or pauses, the wheel sets the volume, and the mouse's back button is Esc. Mouse movement shows the controls; they and the cursor hide after 3 s of playing. Volume, like speed, carries over to the next episode until the app is closed.
- The window opens at 1280×800, centred, the first time. Its size and place, or that it was maximized, are saved 500 ms after it settles, never fullscreen; a saved place on a monitor that is gone opens centred again. Leaving fullscreen returns to maximized when it was maximized before.
- The screen stays on while playing: the portal's Inhibit on Linux, with org.freedesktop.ScreenSaver as the fallback, and SetThreadExecutionState on Windows.
- On Linux the window scale is Xft.dpi / 96, rounded to a whole number, unless `sun.java2d.uiScale` or `J2D_UISCALE` is set.
- The Jellyfin device name is the computer's name (COMPUTERNAME, or the hostname), else "Desktop". Settings live in a JSON file under `$XDG_CONFIG_HOME` or `%APPDATA%`; data and cache under the XDG folders or `%LOCALAPPDATA%\finimal`. There is no background housekeeping: unsynced progress is pushed while the app runs.
- Linux ships one GraalVM native image (`tools/native-image/README.md`), with no JVM build beside it, in three packages. The .deb and .rpm play through the distribution's libmpv. The Flatpak has libmpv 0.41 with FFmpeg, libass and libplacebo built in the manifest (after Celluloid's), on the freedesktop runtime. A Java security fix therefore needs a finimal release. Library bumps come as manifest updates through x-checker-data. AWT is X11 only, so it runs on XWayland under Wayland.
- Windows: the full build carries libmpv-2.dll (shinchiro's builds, which mpv.io links) and its Java. The small build has neither: its launcher (`packaging/windows/Launcher.cs`) finds Java 21+ and libmpv on the machine, or downloads Temurin to `%LOCALAPPDATA%\finimal\java` and libmpv to `%APPDATA%\finimal`, each checked against a pinned SHA-256; closing its progress window cancels. A libmpv-2.dll in `%APPDATA%\finimal` takes precedence, so mpv can be updated without a new finimal.
- `finimal --check-player` plays a generated clip headless and exits 0 when libmpv works: the packaging check in CI, which also proves it fails without libmpv.

## Navigation

Libraries → poster grid → series → seasons → episodes. A series with one season lists its episodes on the series screen.

- Grid: sort by name, date added or release date; an "unplayed only" toggle; search.
- Search opens with the field focused and the keyboard up, once; coming back to it does not reopen the keyboard.
- An empty list says why in one centred line (no results for the query, nothing unplayed, empty library, no movie or TV libraries).
- Series screen: a button at the top plays where to pick up: "Continue S2E5 · Title · 23 min left", or "Play" for an episode not started. It is the keep-next anchor on local state (the unfinished episode last played, else the first unplayed one after it, else the first), never the server's Next Up. Nothing shows once every episode is played.
- A season opened for the first time scrolls to and highlights its up-next episode, when anything in it was played.
- Series and season actions sit in a ⋮ menu in the top bar: "Download all" / "Download season", and "Mark season played/unplayed" (asks first; it drops resume points). A bulk mark gives each episode its own LastPlayedDate a millisecond apart, so the anchor lands on the last one marked played or the first one marked unplayed.
- Episodes: thumbnail, played mark, progress bar.
- Movie posters: played mark, progress bar, download state.
- Tap: resume from the saved position minus 5 s. Desktop, direct play: from the keyframe before that, so no video is fetched or decoded that isn't shown. When that keyframe is more than 10 s earlier, or the start is within the first 10 s, the start is exact, as are seeks and reloads. So is every start in an MPEG-TS or MPEG-PS file, where mpv only finds the keyframe after a position. "Start over" saves position 0 locally, then opens the player, so a restored back stack (process death, activity recreation) never restarts the item again. The item menu (long-press on an episode or movie, or the ⋮ button on an episode): start over, mark played/unplayed, download, delete download. When the item's progress is not synced, the menu says so and offers "Sync now", which pushes all pending events and toasts the outcome.
- A list that fails because the server can't be reached retries by itself when a different network comes up.
- A list that fails to load says why in plain words (can't reach the server, a server error with its status, or a generic message), with the raw error in small text, a Retry button and a Downloads button.
- End of an episode: a "Play next" button. The next episode comes from season order, never from the server's Next Up.

## Playback

- Direct play by default. A file starts as a transcode when it is taller than "Direct play up to" (Auto, 4K, 1080p, 720p), when "Direct play codecs" rules its codec out (Auto checks the device's hardware decoders, including 10-bit; "H.264 only"; "All" trusts the file), or when its codec was learned as choppy at that pixel rate or above. A direct play switches to a transcode when the device cannot decode the file: a decoder error, a decode failure mid-stream, or a video track no decoder supports (Media3 would play the audio over black). Desktop: mpv decodes everything, so only "Direct play up to" applies. The transcode asks for the series' remembered audio language. Each player has its own play session ID, sent with every report, so leaving ends the server's transcode at once.
- When direct play drops frames (two batches of 50 within 30 s at normal speed), a "Choppy? Transcode" button shows for 15 s. It never switches on its own. Pressing it records the codec's pixel rate (width × height × frame rate); later files of that codec at that rate or above start as a transcode. Settings lists the learned codecs with "Forget", and shows the device's hardware decoders ("H.264 1080p, HEVC 10-bit 4K").
- The player takes audio focus: it pauses for calls and other players and ducks under navigation prompts.
- The screen stays on only while playing; paused, ended or failed, it times out.
- On resuming, "Resumed at 23:10 · Start over" shows for 5 s, with the time playback really began at. Buffering to the end is best-effort during a transcode, and the UI says so. Desktop: the note says the transcode is for "Direct play up to".
- Portrait: the video sits on top with episode info below. Swipe up or rotate to enter fullscreen.
- Fullscreen gestures, each one can be turned off:
  - Vertical swipe on the side zones: brightness and volume. Which side controls which is a setting.
  - Swipe down in the center zone exits fullscreen.
  - Horizontal swipe seeks.
  - Double-tap skips ±N s. N is the "skip step" setting, shared with the on-screen rewind and forward buttons.
  - Pinch switches between fit and crop.
  - Press and hold plays at 2x until release; the chosen speed comes back after.
- Audio and subtitle choices are remembered per series, as languages. With nothing remembered, subtitles start as the server's default, which follows the account's subtitle settings in Jellyfin. With a remembered language, they start as the server's default when it is in that language, else that language's first track that isn't forced (forced tracks carry only signs and songs).
- Media segments show a button, never acting on their own: "Skip intro", "Skip recap", and during the credits "Play next" when there is a next episode.
- "Play next" keeps forced fullscreen and the rotation lock, and leaving through "Play next" in the credits reports the episode watched to the end.
- Chapters come from the server's list for the item (a single one counts as none), so a transcode has them too. The seek bar marks each start, and the menu lists them with the current one ticked. Desktop: Page Down and Page Up go to the next and previous chapter; more than 5 s into a chapter, Page Up goes back to its start, as in mpv.
- On-screen controls: back, title (fullscreen only), menu, fullscreen; rewind and forward by the double-tap step, play/pause, and next episode when there is one.
- Player menu: speed, tracks, subtitle size, wireless audio delay, chapters, rotation lock (not on TV). Desktop: speed, audio, subtitles, subtitle size, audio delay, chapters. The current choice is ticked. Speed carries over to the next episode until the app is closed; it is not saved. Subtitle delay is not built yet: Media3 has no subtitle offset, so it needs its own cue timing. Subtitle size applies to text subtitles; ASS keeps its authored size.
- A transcode carries no subtitles (the server drops embedded ones). Embedded text subtitles come as files instead, like external ones, extracted by the server with their styling; a transcoded download fetches them too. Android: playback waits up to 10 s for the subtitle it starts with, and for no other. The rest are fetched during playback; choosing one the player opened without reloads the item in place. A picture subtitle (PGS, VobSub) in the series' remembered language, with no text one in that language, is burned into the video.
- Text subtitles (SRT, VTT, embedded text tracks) are white with a black outline and no background box. The system caption style is ignored. ASS keeps its authored style.
- A white spinner shows while the item loads and while the player buffers. It does not block taps or gestures.
- An item that fails to load and is not downloaded says why like a list does, with Retry and Back.
- A finished download waits at most 2 s for the server before it plays offline.
- A lost connection doesn't stop playback at once: it plays out the buffer, then shows "Reconnecting…" over the last frame and reloads the item at the same position, on a backoff (1, 2, 4, 8, then every 10 s) and at once when a network comes up. Server errors (5xx) count; 4xx do not. After 60 s it gives up and shows the error. Desktop: mpv reconnects on its own for a while, then ends the file early or fails its load; a transcode just stalls. Any of these (an end over 10 s before the duration, a failed load while the server doesn't answer, or 10 s of buffering while it doesn't) starts the same backoff, and a minute later "Can't reach the server." with Retry. A load error while the server answers is the file's and shows at once. Reconnected means the reload loaded with the server answering; a slow connection then buffers as usual, and a user's pause is kept. An early end that comes again right where the file was reloaded, with the server answering, is the file's real end. An early end is never reported as watched. Java has no network-change event, so the desktop waits for the next backoff step.
- A playback error shows a short sentence for common causes (network, timeout, HTTP status, missing file, unsupported format) with Retry and Back, in place of the play buttons. Other errors show a generic sentence with the Media3 error code in small text.
- Wireless audio delay (−200 to 500 ms, also in Settings) holds video back to match Bluetooth headphones and speakers. On Android it applies only while a wireless output is connected, so the speaker and wired outputs stay in sync. It works by reporting the audio clock that much behind, which the video follows. Headphones connected mid-play apply it at once (a seek in place). Desktop: "Audio delay", always applied (mpv's audio-delay).
- Theme follows the system and uses Material You colors.

## Settings

- A whole row toggles its switch. A setting that depends on a gesture turned off is greyed out.
- Log out removes the current account from the device and asks first. When progress is not synced yet, the dialog says how many items, and that they are sent after logging back in to the same server.
- The app version shows at the bottom.

## Buffering and downloads

There is one persistent on-disk store, the scratch (`core`'s `Scratch`), shared by streaming, buffering and downloads, and plain JVM so a desktop app can use it too. The key is the item ID plus the media source ETag, so a file replaced on the server never mixes with bytes from the old one. A finished download keeps playing its own version.

- An entry is a folder per key: a `length` file, then the file in 4 MiB chunks `0`, `1`…. A chunk is written as `<n>.part` and renamed once whole and synced. The sync runs beside the fetch of the next chunk, one at a time, so a crash leaves only `.part` files, which are fetched again. An entry keeps up to four unfinished parts besides the one syncing: one is being written, the others were left by a seek or a broken connection. Only a part that a reader is in can make it more, and they count towards the buffer limit. Every chunk is synced, buffered ones too: they can become part of a download, and after a power cut some filesystems (f2fs, exFAT, NTFS) can keep a file's full length without its bytes, so checking lengths can't replace the sync. Deleting an entry renames its folder to `.deleting-…` and then removes that; a leftover one goes at the next start. No index file to go stale, and no sparse file of the whole film (slow on exFAT SD cards). A part that starts in the middle does have a gap, which exFAT fills with zeros: at most 4 MiB.
- One filler thread per entry is the only writer. It fetches what the open demands ask for, with HTTP ranges, nearest need first: the newest reader (64 MB ahead of what it has sent), then buffer-to-end, then a download from byte 0. A seek elsewhere drops the fetch nobody wants any more. A reader's fetch starts at the byte it wants, not at that byte's chunk, so a seek doesn't wait for up to 4 MiB it doesn't need. A buffer or download later fetches the gap before it, once no reader waits. Bytes from two requests join in one chunk only if both name the same strong ETag or Last-Modified. After an answer without one, without a range, or from another file, the entry drops its parts and fetches from chunk starts until the app restarts. Chunks already on disk are never fetched again.
- The player reads through a loopback HTTP server (`ScratchServer`, `127.0.0.1` with a random token in the path, since other apps can reach loopback ports). Readers never fetch: they wait for the filler and read the chunk being written as its bytes land. When the filler's last try failed (no network, server down), a reader fails at once so the player shows "Reconnecting…"; the player's retry is a new request, which wakes the filler. When a player hangs up, its demand ends 0.1 s later, also while it still waits for bytes. The delay lets it ask for the same bytes again without starting the fetch over.
- Buffering is a buffer-to-end demand from the first frame until the player closes. Started earlier, its requests would get in the way of the ones the first frame waits for.
- Each account has its own download records (`downloads/<userId>/`), so it sees, queues and deletes only its own; the queue runs for the current account, and its notification names only that account's items. The bytes are shared: an item another account also downloaded is stored once, pinned by any account's record, and deleted with the last one. The Downloads screen counts the other accounts' bytes as one total, without titles.
- A download is a whole-file demand on the same entry, marked pinned. Downloads run one at a time in the order requested. Pause and delete act on one episode; the rest of the queue carries on. So does a file the server refuses (HTTP 4xx, e.g. deleted there): that download shows "failed", and Resume tries it again. A finished file whose length differs from the size the server lists (a captive portal or proxy page) is removed and fails the same way. When a chunk can't be written, the buffer is evicted and the write tried again; if that doesn't help, buffering and downloading stop for that entry (the reader still gets chunks while there is room), and the download pauses as "storage full" and the queue stops until Resume or the next start.
- A queued download fetches its item again when it starts, so a file replaced on the server since queuing downloads under its new key.
- Playing an unfinished download needs nothing special: the reader's demand comes first, so the part being watched lands first, and the download takes the rest. What was buffered while watching counts towards the download, and an item fully buffered becomes a finished download at once.
- Buffered entries are evicted oldest-first above a size limit (default 5 GB; the setting steps through 1, 2, 5, 10, 20, 50, 100 GB), counting buffered bytes only. The limit drops further to keep max(2 GB, 5 % of the volume) free. Pinned entries are removed only by the user. An entry is pinned by its download record's file name, so a record that no longer decodes (renamed to `.corrupt`) still keeps its bytes.
- An interrupted fill resumes at the first missing chunk, including after a crash or reboot. When a connection breaks, the entry keeps the chunk's partial bytes until the app restarts, and the next request for that chunk continues after them, so a link that never lasts for 4 MiB still gets a file through. It continues only if the server answers from that offset with the same strong ETag or Last-Modified (Jellyfin sends Last-Modified); otherwise the chunk starts over, so bytes of a replaced file never mix within a chunk. An entry keeps one such part, which the buffer size and eviction don't count. Readers don't see it between the break and the next answer: they fail at once, as above. A buffer fill ends with the player.
- Two toggles, both off by default: "buffer to end on metered" and "download on metered". They follow Android's metered flag, not wifi/cellular. With buffering off on a metered network, the player uses its normal buffer.
- Downloads live in app-specific storage. The SD card can be selected. Switching applies at once and asks first: it deletes every download and the buffer instead of moving them (bytes left on the old volume would be orphaned, and the downloads would silently fetch again).
  - A selected SD card missing at start leaves downloads waiting: the queue and buffering stop, the Downloads screen and queued items say "waiting for SD card", and playback streams. The card is checked again at the next start. Switching to internal storage stays possible, as the way out of a lost card.
- Where data lives:
  - The scratch (downloads and buffer) is in app-specific storage on the selected volume, not the system cache directory: Android may delete cache files at any time, and a download must stay until the user deletes it. The buffer part is held to its own limit instead.
  - Download records, their subtitles and unsynced play state are app files. Subtitles fetched only to stream are deleted by housekeeping.
  - Saved lists and thumbnails are in the system cache directory: they can be fetched again, so "Clear cache" and low storage may remove them.
  - Nothing is backed up or copied to a new phone: downloads are too large, and records without their bytes or login would only mislead.
- "Keep next N downloaded" is per series and off by default.
  - Anchor: the last played episode in season order, specials excluded. Among equal LastPlayedDates (a season marked played on the server) the later episode wins.
  - Checked when the app opens and whenever playback stops, once a network is up.
  - It deletes only episodes it downloaded itself, after they are marked played.
  - Changing N runs the check at once. Turning it off deletes its played and unfinished downloads; its finished, unplayed ones stay as regular downloads.
- Deleting a download asks first, naming the item. A dialog, not undo: the bytes go at once.
- "Download all" (series) and "Download season" say how many episodes are new, and their total size when the server lists every file's size, before queuing. With nothing new, a toast says so; when the items can't be fetched, it says why instead.
- One Downloads screen shows the queue, pause/resume, delete and storage use. It is also the offline screen: when the server cannot be reached, downloads play and every other list shows its last saved copy, if any; a non-downloaded item then fails to open with the usual error.
  - Unfinished downloads come first, in the order they will download; finished ones follow, grouped by series.
  - A queued item shows its place in the queue ("queued #2"). When the current network blocks the queue (none, or metered with "download on metered" off), it says so instead. The toast after queuing does the same.
  - Storage use: total downloads, buffer cache against its limit, and free space on the download volume.
- A running download shows a notification; tapping it opens the Downloads screen. The notification permission (Android 13+) is asked when the user queues downloads or turns "keep next N" on, not at start; Android stops asking after two denials. Denying it does not stop downloads.

## Sync

The root cause of "the series restarts from episode 1" in other clients:

- The server marks an item Played at position 0 when a stop report has no position.
- Next Up falls back to the first unplayed episode when no episode in the series is Played.
- Offline sync that drops Played or LastPlayedDate makes this worse.

Rules:

1. Report progress every 10 s, and on pause, seek, backgrounding and stop. Every stop report carries a position.
2. Never read Next Up or Resume from the server.
3. With no connection, append events to a local queue. Replay them through `POST /UserItems/{id}/UserData` with PlaybackPositionTicks, Played and LastPlayedDate. Server state for every pending item comes from one list request. One failing item does not hold up the rest; an item the server no longer has (HTTP 404) is dropped from the queue. An unreachable server stops the replay at once instead of timing out once per item, and replays already waiting behind it stop with it instead of timing out one after another. Their events stay queued, and the next replay tries the server again. So does a waiting one when the device has changed networks since.
4. Conflicts: the newer LastPlayedDate wins. Local dates are on the server's clock (offset from the HTTP `Date` header, saved for offline plays), so a phone clock that runs fast can't beat a later play elsewhere.
5. Offline plays use the server's default limits: under 5 % stores position 0, over 90 % marks played and stores 0.
6. Opening a list first pushes pending events, then fetches. If the push or fetch fails, show local state marked "not synced". A list visited before shows its last result while this runs: from memory, or after a restart from a copy on disk (search results excepted; logging out deletes them). If the fetch fails, that copy stays up under a line saying why, with Retry. The copy is display only: it never feeds sync or keep-next. A library with no copy at all shows its first 100 titles while the whole list loads: display only too, never saved, and also asked for after the push. That first whole list loads to the end when its screen is left, so going in and out of films doesn't start it again; asking for another library's first list, or an account switch, stops it. If play state changed here while it loaded, it shows like a saved copy and is fetched again. A list the app is already fetching ahead of its screen isn't asked for twice: the screen takes that answer over, or its failure, if nothing was waiting to be pushed when it started and no play state changed here since. Any other list stops loading when its screen is left.
7. Read play state only from list endpoints (`/Items?ids=`). On server 12.3.0, `/Items/{id}` and `/UserItems/{id}/UserData` kept returning a state from before a media file was replaced and rescanned, while list endpoints and the database were correct. A restart cleared it.
8. The SDK's `LocalDateTime` is in the device's zone, not UTC.
9. Unsynced state is kept per server and user, in its own file: progress kept over a logout waits for that account and never reaches another. One flush runs at a time.
10. Resume guard: within 30 s of starting, without a seek, a report that would move a resume point back under 5 % reports the start position instead. A player leaving before it loaded reports nothing. Playback that began at a keyframe reports the start position (the saved one minus 5 s) until it gets there, however long that takes, so opening and leaving never moves the resume point back by more than the 5 s.
11. The played flag a report carries is the latest this process recorded (until a newer server state is fetched), so "Mark played" during playback isn't undone by the player's load-time copy. A server state without a date counts as newer: marking an item unplayed in Jellyfin clears its date. "Start over" takes the flag from the list it was picked in.
12. Every local play-state change is also written into the download's stored item, and housekeeping refreshes downloaded items from the server, so offline playback resumes from the latest position.
13. The only local play state is what is not synced yet. An item with nothing pending shows and resumes from the server's state, so progress from another device or client carries over: position, played flag and the series' Continue button. Playing an item that is itself pending doesn't wait for the queue: it starts from the newer of the local and the server's state (rule 4), and a local state that lost is dropped. The queue pushes one that won. The server dates an unplayed item when its playback starts and keeps the old position, so a local state still in the queue then is dated again and stays the newer one.
14. Leaving a player that stayed paused since its last report, with no seek, records nothing new. Its stop keeps that report's date and ends the server's session as failed, which leaves the server's play state alone. Otherwise a phone left paused while the episode went on on the TV would set the TV's progress back when closed. Pressing play in that player plays on from where it paused, which the viewer sees.
15. Newer wins also when the other device is behind: a rewatch of an earlier part elsewhere moves the resume point back, because finimal can't tell a rewatch from another client's mistake. Marking played or unplayed elsewhere doesn't set a newer date (unplayed clears it), so a pending offline play of the same item wins over it.

## Testing

- Unit tests in `core`: sync queue, conflict rule, played limits, the keep-next-N anchor, eviction, and the scratch against a local origin server (streaming, ranges, seeks pre-empting the fill, resuming after a dropped connection or a crash's `.part`, refusals, wrong sizes, servers ignoring ranges, an unreachable server, players hanging up mid-body).
- Downloads and the buffer moved from Media3's cache to the scratch in 0.7. There is no migration: the old cache is deleted at start, and existing downloads fetch again.
- A local Jellyfin server in Docker with sample media for end-to-end checks.

## Smooth frames

- Keep work that grows with the size of a library off the UI thread. A refresh is compared with the shown list on another thread and keeps the objects of unchanged items (`keepUnchanged`), so only changed rows are drawn again. Changing the sort is the exception: the cached list is sorted at once, so the new order shows without a blank frame.
- A just opened poster grid fills over a few frames (`rememberGridFill`): a wide window holds 60 posters, and the first row shows sooner when the rest follow.
- Compose has no list prefetch on the desktop. `ListPrefetch` supplies one, so rows are composed between frames instead of in the frame that scrolls them in.
- Measuring: `tools/gradle-in-container.sh :desktop:frameBench` drives the real screens against a fake server with 2,000 movies and prints the longest single piece of UI-thread work of each action, in CPU time, so a busy machine doesn't skew it.

## Start-up

- Release APKs embed the baseline profile at `assets/art-profile/baseline.prof` (`tools/release.sh`), so Android 15+ compiles the app when it is installed. `app/src/main/baseline-prof.txt` covers finimal and the libraries its launch and first list load run through; during release builds, third-party AAR profile rules are demoted from startup/AppImage flags to hot AOT (`HP`) so `base.art` stays small while Compose/Material/Media3 remain AOT-compiled in `base.odex`.
- Cold start with a single logged-in account (or zero accounts) renders its first frame with lightweight Android Views (`FastStart.kt`: `LibrariesFastView` / `LoginFastView`) and hands off seamlessly to Compose `Root` on the first navigation action, keeping Compose, Material 3, OkHttp, and `kotlinx.serialization` off the cold-start critical path.
- Shortly after the first frame, Android draws one hidden Compose screen (`MainActivity.warmCompose`) under the library list, so the first tap doesn't wait for hundreds of classes to load. The desktop does the same off-screen on a background thread (`ComposeHost.warmInBackground`), several times over, because its code also has to be compiled.
- UI icons and fast-start geometric primitives (dividers, circular avatar backdrop, outlined borders, pill button) render through a 1.7 KB custom icon font (`finimal_icons.ttf`) so Frame 1 batches into a single HWUI `AtlasTextOp` shader instead of compiling multiple GPU shaders.
- The Libraries list from the last visit is cached as a compact TSV snapshot alongside the JSON cache and read off the main thread at app start, so the first frame shows the libraries without loading `BaseItemDto` or `kotlinx.serialization`.
- Only what the first frame needs runs before it. `androidx.startup.InitializationProvider` is removed completely (zero startup ContentProviders); `OkHttp`, `Media` scratch storage, WorkManager, `ProfileInstaller` (API < 35), the codec-list read, and queue kicks all initialize lazily or after `MainActivity`'s first frame (`App.afterFirstFrame`).
- The splash goes without Android's fade-out, and the starting window follows the system's light or dark mode.
- Measuring: install with `adb install --no-incremental` (an incremental install skips compilation), then take the median `am start -W` TotalTime of at least 10 cold starts.
- Desktop cold start: opens a lightweight Swing `JFrame` (`FastStart.kt`: single-component Java2D `LibrariesFastPanel` / `AccountsFastPanel`, or `LoginFastPanel`) with zero Compose, Skiko, Material 3, Coil, OkHttp, JNA, or `kotlinx.serialization` on the critical path, handing off seamlessly to a `ComposePanel` inside the same `JFrame` on first navigation and pre-warming Coil, Skiko, `FontMgr`, and `libmpv` sequentially off-EDT after Frame 1 paints.
  - Settings (`JsonFileStore`) use a flat hand-written JSON reader/writer, `ListSnapshots` uses pure-Kotlin SHA-1, and `Xft.dpi` / portal dark mode use pure-Java Unix domain sockets (cached per `DISPLAY` in `settings.json` and refreshed after Frame 1).
  - On Linux the native image starts with no class loading or JIT warm-up. On Windows, release packaging joins ProGuard output into a single uncompressed JAR, pre-extracts `jnidispatch`, dumps the bundled runtime's base `classes.jsa`, runs with `-XX:CICompilerCount=2` (plus `-XX:+UseSerialGC` on Java 23+), and uses Project Leyden AOT Cache (`-XX:AOTCacheOutput` / `-XX:AOTCache`) on Java 25+ or dynamic AppCDS on Java 21–24.
