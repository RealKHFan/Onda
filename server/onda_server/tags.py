"""A song's details: from its tags (mutagen), else from its file and folder names; missing tags can be written back."""
import re

import mutagen
from mutagen.flac import FLAC, Picture
from mutagen.id3 import APIC, ID3
from mutagen.mp4 import MP4, MP4Cover

NUMBER = re.compile(r"^(\d{1,3})(?:\s*[-._]\s*|\s+)(?=\S)")
TEXT = ("title", "artist", "album", "albumArtist", "genre")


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


def read(path):
    """Everything found in the file: text tags, numbers, length, bit rate, and the cover (bytes, mime) or None."""
    out = {"title": None, "artist": None, "album": None, "albumArtist": None, "genre": None, "track": 0, "disc": 0, "year": 0,
           "duration": 0, "bitRate": 0, "cover": None}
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
    easy = mutagen.File(path, easy=True)
    t = easy.tags if easy is not None and easy.tags is not None else {}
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
    """Writes [add] (title, artist, album, track, cover) into the file; False when this kind of file can't take them."""
    try:
        easy = mutagen.File(path, easy=True)
    except mutagen.MutagenError:
        return False
    if easy is None:
        return False
    if easy.tags is None:
        try:
            easy.add_tags()
        except Exception:
            return False
    before = _first(easy.tags.get("artist"))
    for k in ("title", "artist", "album"):
        if add.get(k):
            easy.tags[k] = add[k]
    # The album artist follows when it was the same as the artist (else albums would stay under the old name).
    if add.get("artist") and before and (_first(easy.tags.get("albumartist")) or "").lower() == before.lower():
        try:
            easy.tags["albumartist"] = add["artist"]
        except Exception:  # noqa: BLE001 — a kind of file without that tag keeps it as it is
            pass
    if add.get("track"):
        easy.tags["tracknumber"] = str(add["track"])
    easy.save()
    if add.get("cover"):
        data, mime = add["cover"]
        f = mutagen.File(path)
        if isinstance(f, FLAC):
            p = Picture()
            p.type, p.mime, p.data = 3, mime, data
            f.add_picture(p)
            f.save()
        elif isinstance(f, MP4):
            f.tags["covr"] = [MP4Cover(data, MP4Cover.FORMAT_PNG if mime == "image/png" else MP4Cover.FORMAT_JPEG)]
            f.save()
        elif isinstance(f.tags, ID3):
            f.tags.add(APIC(encoding=3, mime=mime, type=3, desc="Cover", data=data))
            f.save()
        # Other formats (Ogg, Opus…) keep the text tags only.
    return True
