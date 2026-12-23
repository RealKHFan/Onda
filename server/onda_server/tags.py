"""A song's details: from its tags (mutagen), else from its file and folder names; missing tags can be written back."""
import base64
import math
import os
import re
import subprocess

import mutagen
from mutagen.flac import FLAC, Picture
from mutagen.id3 import APIC, ID3, TALB, TIT2, TPE1, TPE2, TRCK
from mutagen.mp4 import MP4, MP4Cover

LYRICS_MAX = 100_000
LRC_TIME = re.compile(r"\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]")

NUMBER = re.compile(r"^(\d{1,3})(?:\s*[-._]\s*|\s+)(?=\S)")
TEXT = ("title", "artist", "album", "albumArtist", "genre")


class Unwritable(Exception):
    """This file can't take details; the message says why."""


# WAV and AIFF hold ID3 frames, which mutagen's easy names don't cover.
FRAMES = {"title": TIT2, "artist": TPE1, "album": TALB, "albumartist": TPE2, "tracknumber": TRCK}


class _Frames:
    """The easy names ("title", …) on plain ID3 frames."""

    def __init__(self, id3):
        self.id3 = id3

    def get(self, name, default=None):
        frame = FRAMES.get(name)
        got = self.id3.getall(frame.__name__) if frame else []
        return [str(t) for t in got[0].text] if got else default

    def __setitem__(self, name, value):
        self.id3.setall(FRAMES[name].__name__, [FRAMES[name](encoding=3, text=[value])])


def _easy(f):
    t = getattr(f, "tags", None)
    return _Frames(t) if isinstance(t, ID3) else t


def _really(path):
    """What a file is by its first bytes, for one named otherwise ("song.mp3" that's a WebM video's sound)."""
    try:
        with open(path, "rb") as fh:
            head = fh.read(12)
    except OSError:
        return ""
    if head[:4] == b"\x1a\x45\xdf\xa3":
        return "it's a WebM or Matroska file inside"
    if head[4:8] == b"ftyp":
        return "it's an MP4 file inside"
    if head[:1] in (b"<", b"{"):
        return "it's a web page or text inside, not music"
    return ""


def from_names(rel):
    """ "Artist - Title.mp3" or "01 Title.mp3" in "Artist/Album/", a leading track number dropped (as Onda does on the PC). """
    parts = [p for p in rel.split("/") if p]
    file = parts[-1] if parts else rel
    dirs = parts[:-1]
    base = file.rsplit(".", 1)[0].strip() if "." in file else file.strip()
    track = 0
    m = NUMBER.match(base)
    if m:
        track = int(m.group(1))
        base = base[m.end():]
    dash = base.find(" - ")
    artist = base[:dash].strip() if dash > 0 else ""
    if not artist:
        artist = dirs[-2] if len(dirs) >= 2 else (dirs[-1] if dirs else "Unknown artist")
    title = (base[dash + 3:] if dash > 0 else base).strip() or file
    album = dirs[-1] if len(dirs) >= 2 or (len(dirs) == 1 and dash > 0) else ""
    return {"title": title, "artist": artist, "album": album, "albumArtist": artist, "track": track}


def _first(v):
    if isinstance(v, list):
        v = v[0] if v else None
    return str(v).strip() if v is not None and str(v).strip() else None


def _number(v):
    v = _first(v)
    m = re.match(r"\s*(\d+)", v or "")
    return int(m.group(1)) if m else 0


def cover(f):
    """The embedded front cover (bytes, mime) of a mutagen file, or None."""
    tags = getattr(f, "tags", None)
    if isinstance(f, FLAC) and f.pictures:
        p = next((p for p in f.pictures if p.type == 3), f.pictures[0])
        return p.data, p.mime or "image/jpeg"
    if isinstance(tags, ID3):
        pics = tags.getall("APIC")
        if pics:
            p = next((p for p in pics if p.type == 3), pics[0])
            return p.data, p.mime or "image/jpeg"
    if isinstance(f, MP4) and tags and tags.get("covr"):
        c = tags["covr"][0]
        return bytes(c), "image/png" if c.imageformat == MP4Cover.FORMAT_PNG else "image/jpeg"
    if tags is not None and hasattr(tags, "get") and tags.get("metadata_block_picture"):
        import base64
        try:
            p = Picture(base64.b64decode(tags["metadata_block_picture"][0]))
            return p.data, p.mime or "image/jpeg"
        except Exception:
            return None
    return None


def _text(v):
    if isinstance(v, list):
        v = "\n".join(str(x) for x in v)
    if isinstance(v, bytes):
        v = v.decode("utf-8", errors="replace")
    v = str(v).replace("\r\n", "\n").strip() if v is not None else ""
    return v[:LYRICS_MAX] or None


def lyrics(f):
    """Lyrics kept in the file (ID3 USLT/SYLT, Vorbis LYRICS, MP4 ©lyr), as plain text or LRC lines; None when there are none."""
    tags = getattr(f, "tags", None)
    if tags is None:
        return None
    if isinstance(tags, ID3):
        for frame in tags.getall("SYLT"):  # synced: (text, ms) pairs, written out as LRC
            if getattr(frame, "format", 2) == 2 and frame.text:
                return _text("\n".join(f"[{t // 60000:02d}:{t // 1000 % 60:02d}.{t % 1000 // 10:02d}]{x.strip()}" for x, t in frame.text))
        uslt = tags.getall("USLT")
        return _text(uslt[0].text) if uslt else None
    if isinstance(f, MP4):
        return _text(tags.get("\xa9lyr"))
    if hasattr(tags, "get"):
        return _text(tags.get("lyrics") or tags.get("unsyncedlyrics"))
    return None


def _db(v):
    m = re.match(r"\s*([-+]?\d+(?:\.\d+)?)", _text(v) or "")
    return float(m.group(1)) if m else None


def replay_gain(f):
    """The ReplayGain track gain (dB) and peak (1.0 = full scale) a tagger already stored, or None."""
    tags = getattr(f, "tags", None)
    if tags is None:
        return None
    gain = peak = None
    if isinstance(tags, ID3):
        for t in tags.getall("TXXX"):
            d = (t.desc or "").lower()
            if d == "replaygain_track_gain":
                gain = _db(t.text)
            elif d == "replaygain_track_peak":
                peak = _db(t.text)
    elif isinstance(f, MP4):
        gain = _db(tags.get("----:com.apple.iTunes:replaygain_track_gain"))
        peak = _db(tags.get("----:com.apple.iTunes:replaygain_track_peak"))
    elif hasattr(tags, "get"):
        gain, peak = _db(tags.get("replaygain_track_gain")), _db(tags.get("replaygain_track_peak"))
    if gain is None or not -60 < gain < 60:
        return None
    return [round(gain, 2), round(peak, 4) if peak and 0 < peak < 10 else 1.0]


def length(path, ffprobe=None, timeout=120):
    """The song's length in whole seconds through ffprobe, for files whose tags don't say it (or mutagen can't read); 0 if unknown."""
    try:
        r = subprocess.run([ffprobe or os.environ.get("ONDA_FFPROBE", "ffprobe"), "-v", "error", "-show_entries", "format=duration",
                            "-of", "default=noprint_wrappers=1:nokey=1", path], capture_output=True, text=True, timeout=timeout)
        return max(0, int(round(float(r.stdout.strip().splitlines()[0])))) if r.returncode == 0 and r.stdout.strip() else 0
    except (OSError, subprocess.SubprocessError, ValueError, IndexError):
        return 0


def loudness(path, ffmpeg=None, timeout=600):
    """
    Measures the song (EBU R128 through ffmpeg) as a ReplayGain track gain (-18 LUFS reference) and its true peak; None when
    ffmpeg isn't there or can't read it.
    """
    try:
        r = subprocess.run([ffmpeg or os.environ.get("ONDA_FFMPEG", "ffmpeg"), "-hide_banner", "-nostats", "-i", path, "-map", "0:a:0",
                            "-filter:a", "ebur128=peak=true", "-f", "null", "-"], stdin=subprocess.DEVNULL, capture_output=True,
                           timeout=timeout)
    except (OSError, subprocess.TimeoutExpired):
        return None
    out = r.stderr.decode(errors="replace")
    summary = out[out.rfind("Summary:"):] if "Summary:" in out else ""
    i = re.search(r"\bI:\s*([-\d.]+) LUFS", summary)
    pk = re.search(r"Peak:\s*([-\d.]+|-inf) dBFS", summary)
    if r.returncode != 0 or not i or float(i.group(1)) < -60:
        return None  # silence or unreadable
    peak = 10 ** (float(pk.group(1)) / 20) if pk and pk.group(1) != "-inf" else 1.0
    return [round(-18 - float(i.group(1)), 2), round(min(peak, 10.0), 4)]


def lrc_lines(text):
    """LRC text as (ms, line) pairs in time order; None when it has no time stamps (plain lyrics)."""
    lines = []
    for raw in (text or "").splitlines():
        stamps = list(LRC_TIME.finditer(raw))
        if not stamps or stamps[0].start() != 0:
            continue
        words = raw[stamps[-1].end():].strip()
        for m in stamps:
            frac = m.group(3) or "0"
            ms = int(frac) * (10 if len(frac) == 2 else 100 if len(frac) == 1 else 1)
            lines.append((int(m.group(1)) * 60_000 + int(m.group(2)) * 1000 + ms, words))
    return sorted(lines, key=lambda x: x[0]) or None


def read(path):
    """Everything found in the file: text tags, numbers, length, bit rate, and the cover (bytes, mime) or None."""
    out = {"title": None, "artist": None, "album": None, "albumArtist": None, "genre": None, "track": 0, "disc": 0, "year": 0,
           "duration": 0, "bitRate": 0, "cover": None, "lyrics": None, "gain": None}
    try:
        f = mutagen.File(path)
    except mutagen.MutagenError:
        return out  # not readable as audio: the names have to do
    if f is None:
        return out
    if f.info:
        out["duration"] = int(round(getattr(f.info, "length", 0) or 0))
        out["bitRate"] = int((getattr(f.info, "bitrate", 0) or 0) / 1000)
    out["cover"] = cover(f)
    out["lyrics"], out["gain"] = lyrics(f), replay_gain(f)
    easy = mutagen.File(path, easy=True)
    t = _easy(easy) if easy is not None and easy.tags is not None else {}
    for key, names in (("title", ["title"]), ("artist", ["artist"]), ("album", ["album"]), ("albumArtist", ["albumartist", "album artist"]),
                       ("genre", ["genre"])):
        out[key] = next((_first(t.get(n)) for n in names if _first(t.get(n))), None)
    out["track"] = _number(t.get("tracknumber"))
    out["disc"] = _number(t.get("discnumber"))
    out["year"] = _number(t.get("date") or t.get("originaldate") or t.get("year"))
    return out


def missing(found, names, folder_cover):
    """What to write into the file: name-based details its tags lack, and the folder's picture when it has no cover."""
    add = {k: names[k] for k in ("title", "artist", "album") if not found.get(k) and names.get(k)}
    if not found.get("track") and names.get("track"):
        add["track"] = names["track"]
    if not found.get("cover") and folder_cover:
        add["cover"] = folder_cover
    return add


def write(path, add):
    """Writes [add] (title, artist, album, track, cover) into the file; [Unwritable] with the reason when it can't take them."""
    try:
        easy = mutagen.File(path, easy=True)
    except mutagen.MutagenError as e:
        raise Unwritable(_really(path) or f"the file looks damaged ({e})") from e
    if easy is None:
        raise Unwritable(_really(path) or "it isn't a kind of file Onda can write details into")
    if easy.tags is None:
        try:
            easy.add_tags()
        except Exception as e:  # noqa: BLE001 — .aac and the like have no place for them
            raise Unwritable(f"this kind of file ({type(easy).__name__}) has no place for details") from e
    easy_tags = _easy(easy)
    before = _first(easy_tags.get("artist"))
    for k in ("title", "artist", "album"):
        if add.get(k):
            easy_tags[k] = add[k]
    # The album artist follows when it was the same as the artist (else albums would stay under the old name).
    if add.get("artist") and before and (_first(easy_tags.get("albumartist")) or "").lower() == before.lower():
        try:
            easy_tags["albumartist"] = add["artist"]
        except Exception:  # noqa: BLE001 — a kind of file without that tag keeps it as it is
            pass
    if add.get("track"):
        easy_tags["tracknumber"] = str(add["track"])
    easy.save()
    if add.get("cover"):
        # The new picture replaces the old front cover (a file with two would show either).
        data, mime = add["cover"]
        f = mutagen.File(path)
        p = Picture()
        p.type, p.mime, p.data, p.desc = 3, mime, data, "Cover"
        if isinstance(f, FLAC):
            f.clear_pictures()
            f.add_picture(p)
        elif isinstance(f, MP4):
            f.tags["covr"] = [MP4Cover(data, MP4Cover.FORMAT_PNG if mime == "image/png" else MP4Cover.FORMAT_JPEG)]
        elif isinstance(f.tags, ID3):
            f.tags.delall("APIC")
            f.tags.add(APIC(encoding=3, mime=mime, type=3, desc="Cover", data=data))
        elif f.tags is not None and hasattr(f.tags, "get"):  # Ogg Vorbis / Opus
            f.tags["metadata_block_picture"] = [base64.b64encode(p.write()).decode("ascii")]
        else:
            return
        f.save()
