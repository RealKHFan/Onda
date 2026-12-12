# Onda Server

Your Proton Drive music for Onda on your phone and PC, from a home server (a Raspberry Pi with CasaOS, for example), so your PC doesn't need to be on.

- **Your own sign-in per person.** The first account is the admin; the admin adds the others.
- **Each user connects their own Proton Drive** on Proton's own sign-in page (a link the server gives you). The server uses Proton's official [Drive CLI](https://proton.me/support/drive-cli) and never sees a Proton password. Each user's Proton sign-in is kept in that user's own password store (the CLI's `pass` option, encrypted with a key of that user's).
- **Shared libraries.** The admin can let a user also listen to another user's songs (read-only).
- **Song details from the files.** Songs are listed by name right away; then the server reads each file's tags (title, artist, album, track, year, genre, length, cover) one at a time in the background, pausing while someone listens. Details a file lacks (from its file and folder names, and a `cover.jpg` in its folder) are written into it and uploaded as a new revision, so Drive keeps the old version (you can turn this off). Everything also goes into `Onda/onda-library.json` in your Drive, so a new server doesn't have to read every song again.
- **Streams while it downloads.** A song starts playing while it still comes from Proton Drive, then stays cached (5 GB by default; the least recently played go first). Several people can listen at once.
- **Subsonic API.** Onda's "Music server" setting connects to it like to Navidrome; other Subsonic apps work too (JSON responses). `startScan`/`getScanStatus` look through your Drive folders on request (Onda's "Check Proton Drive now"), `ondaRename` renames a song's file in your own Drive (Onda's "Rename files"; the song keeps its id; with `queue=1` it answers at once and renames in the background, one after another, also after a restart: `getScanStatus` gives `ondaRenaming`, how many are left, and `ondaRenameFailed`), and `ondaWriteTags` queues title, artist and album to be written into a song's file (Onda's "Write your edits into the files"; written in the background as a new revision, so Drive keeps the old one; it answers at once without looking through your Drive again, a pass already running takes it on, `getScanStatus` gives `ondaWriting`, how many are left, and `ondaWriteFailed`; a rename of the same file waits until it's uploaded). Since 0.1.7 both take a whole list in one form post (`items`, a JSON array; what can't be taken comes back in `ondaRefused`), `ondaPutCover` takes a JPEG or PNG (the request body, at most 10 MB) that `ondaWriteTags` can then write into files (`cover` = its SHA-256, `coverFrom` = where it came from, returned as `ondaCoverFrom`).
- **Lyrics from your files.** An `.lrc` file next to a song (same name), or lyrics kept in the file itself, come through OpenSubsonic's `getLyricsBySongId` (timed lines when there are time stamps); songs that have them say `ondaLyrics`.
- **Even loudness.** While it reads each song, the server measures its loudness once (EBU R128 with ffmpeg, or the ReplayGain a tagger already stored) and gives it with the song as OpenSubsonic `replayGain`, so apps don't download songs to measure them.
- **Songs told by their sound.** `ondaIdentify` (a list of song ids and your AcoustID application key, kept for next time) fingerprints each file with Chromaprint's `fpcalc` and asks AcoustID which recording it is; only the fingerprint and the length are sent. Answers come with the song as `ondaIdentified` (title, artist, album, score); `forget=1` drops them, `stop=1` ends the round (0.1.11), and `getScanStatus` says whether a key is kept (`ondaAcoustidKey`). Get a free key at https://acoustid.org (sign in, then "Register a new application").

It's for your home network and VPN (WireGuard): it speaks plain HTTP, like Navidrome, so don't open its port to the internet.

## Install on CasaOS
1. In CasaOS: **App Store → Custom Install** (the + at the top right) **→ Import**, paste [docker-compose.yml](docker-compose.yml), then **Install**.
2. Open Onda Server from the CasaOS dashboard (or `http://<your server>:4747`) and create the admin account.
3. **Connect Proton Drive**, then **Open Proton sign-in** and sign in on Proton's page. Back on the server's page it shows "Connected".
4. **Add a folder**: pick the Drive folder with your music. Songs show up within seconds; their details fill in over the next hours (each song is downloaded once for that).
5. In Onda (phone and PC): **Settings → Music server**: the address (`http://10.0.0.2:4747`, say), your name and password.

To add someone: **Users → Add a user**. They sign in on the same page and connect their own Proton Drive. Tick "Also listens to" to share a library.

## Update
Once, in a terminal on the machine the server runs on (over SSH, say):
```
curl -fsSLo onda-update.sh https://raw.githubusercontent.com/RealKHFan/Onda/main/server/onda-update.sh && sudo sh onda-update.sh --install
```
After that, either press **Update now** under **Server update** on the server's page (admins), or run `sudo onda-update`.

It downloads the newest image and puts the container on it with everything else as it was (CasaOS's folders, port and settings), then removes the old image. If the new version doesn't keep running, the old one is started again and the page says so. Users, sign-ins and songs are in `/data` and stay. The button works like this: the page leaves `update-requested` in the data folder; a systemd path unit (`onda-update.path`) sees it and runs `onda-update --from-button`, which writes `update-status.json` back. The server itself never gets access to Docker: only `onda-update` does, for the minute it runs, through a short-lived container of the new image (`python3 -m onda_server.update`, no network). `sudo onda-update --uninstall` takes the button and the command away. The container is `onda-server` unless `ONDA_CONTAINER` names another; it follows the image tag it was made with (`latest` in the CasaOS file).

Without the script: in CasaOS, pull `ghcr.io/realkhfan/onda-server:latest` and recreate the container.

## Without CasaOS
```
docker run -d --name onda-server --restart unless-stopped -p 4747:4747 \
  -v /srv/onda/data:/data -v /srv/onda/cache:/cache ghcr.io/realkhfan/onda-server:latest
```

## Settings
| Variable | Default | |
|---|---|---|
| `ONDA_CACHE_GB` | 5 | Songs kept after playing, in GB |
| `ONDA_PORT` | 4747 | Port inside the container |

## Good to know
- `/data` holds the users (passwords encrypted with a key in the same folder), everyone's Proton sign-ins and the song lists. Back it up and keep it private.
- Songs stream in their original format. A lower quality set in Onda isn't applied (the server doesn't convert).
- Playlists stay in Onda (and sync between phone and PC); the server has none.
- The image is built for amd64 and arm64 (Raspberry Pi 4/5 with a 64-bit OS) and contains Proton's Drive CLI 0.9.0, checked against its SHA-512.

## Development
`python3 -m unittest discover -s server/tests` runs the tests against a stand-in for Proton's CLI (needs `mutagen` and `cryptography`; with `ffmpeg`, `gpg` and `pass` installed, the tag-format and password-store tests run too).
