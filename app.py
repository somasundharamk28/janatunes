"""Backend for the music player.

ytmusicapi is used only to find songs (home page, search, queues, lyrics).
Playback happens in the browser through YouTube's official embedded player.
"""

import colorsys
import logging
import os
import random
import re
import time
from functools import lru_cache
from io import BytesIO
from pathlib import Path
from urllib.parse import urlparse

import requests
from fastapi import FastAPI, HTTPException, Query
from fastapi.middleware.cors import CORSMiddleware
from fastapi.staticfiles import StaticFiles
from PIL import Image
from ytmusicapi import YTMusic
from ytmusicapi.navigation import SECTION_LIST, SINGLE_COLUMN_TAB, nav
from ytmusicapi.parsers.browsing import parse_mixed_content

log = logging.getLogger("janatunes")
app = FastAPI(title="Music Player")
# the Android app (mobile/) carries its own copy of public/ and calls this API from https://localhost
app.add_middleware(CORSMiddleware, allow_origins=["https://localhost", "http://localhost"], allow_methods=["GET"])
# unauthenticated. YTM_LOCATION picks the country, YTM_GENRE the YouTube Music genre for the home page
yt = YTMusic(location=os.environ.get("YTM_LOCATION", "IN"))
GENRE = os.environ.get("YTM_GENRE", "Tamil")

# Vercel serves public/ from its CDN; locally FastAPI serves it (see the mount at the bottom)
STATIC_DIR = Path(__file__).parent / "public"
HOME_TTL = 30 * 60  # seconds
NOT_THE_SAME_SONG = ("cover", "karaoke", "instrumental", "remix", "lofi", "lo-fi", "slowed", "reverb", "8d", "mashup")
DEFAULT_THEME = {
    "accent": "#ff2d46",
    "np-top": "#cc332f",
    "np-mid": "#b0252a",
    "np-bottom": "#8c171c",
    "glow": "#ff7a2f",
    "tint": "#2a1414",
    "control": "#f6e27f",
    "on-accent": "#ffffff",
}
_home_cache: dict = {"at": 0.0, "data": None}


def best_thumbnail(thumbnails: list[dict] | None) -> str | None:
    if not thumbnails:
        return None
    url = thumbnails[-1]["url"]
    # googleusercontent thumbnails can be requested at any size
    return re.sub(r"=w\d+-h\d+", "=w544-h544", url)


def to_track(item: dict) -> dict:
    return {
        "videoId": item["videoId"],
        "title": item.get("title") or "Unknown title",
        "artists": ", ".join(a["name"] for a in item.get("artists") or []) or "Unknown artist",
        "album": (item.get("album") or {}).get("name"),
        "duration": item.get("duration") or item.get("length"),
        "thumbnail": best_thumbnail(item.get("thumbnails") or item.get("thumbnail")),
    }


def to_mix(item: dict, subtitle: str) -> dict:
    return {
        "title": item.get("title") or subtitle,
        "subtitle": item.get("description") or subtitle,
        "playlistId": item["playlistId"],
        "thumbnail": best_thumbnail(item.get("thumbnails")),
    }


def dedupe(tracks: list[dict]) -> list[dict]:
    seen: set[str] = set()
    return [t for t in tracks if not (t["videoId"] in seen or seen.add(t["videoId"]))]


def playlist_tracks(playlist_id: str, limit: int = 50) -> list[dict]:
    tracks = yt.get_watch_playlist(playlistId=playlist_id, limit=limit)["tracks"]
    return [to_track(t) for t in tracks if t.get("videoId")]


@lru_cache(maxsize=64)
def theme_from_cover(url: str) -> dict:
    """App colours built around the most prominent colour of an album cover."""
    image = Image.open(BytesIO(requests.get(url, timeout=10).content)).convert("RGB").resize((48, 48))
    buckets: dict[int, list[float]] = {}  # hue bucket -> [weight, weighted hue, weighted saturation]
    pixels = image.tobytes()
    for i in range(0, len(pixels), 3):
        h, l, s = colorsys.rgb_to_hls(pixels[i] / 255, pixels[i + 1] / 255, pixels[i + 2] / 255)
        if s < 0.25 or not 0.12 < l < 0.88:
            continue  # greys, near-black and near-white say nothing about the cover's colour
        weight = s * s * (1.2 - abs(l - 0.5) * 2)  # vivid colours carry the mood of a cover
        if 0.02 < h < 0.11 and s < 0.75:
            weight *= 0.35  # skin tones are on most covers and say little about the song
        bucket = buckets.setdefault(int(h * 24) % 24, [0.0, 0.0, 0.0])
        bucket[0] += weight
        bucket[1] += weight * h
        bucket[2] += weight * s
    if not buckets:
        return DEFAULT_THEME
    weight, wh, ws = max(buckets.values(), key=lambda b: b[0])
    hue, sat = wh / weight, ws / weight

    def hex_(lightness: float, saturation: float, h: float = hue) -> str:
        r, g, b = colorsys.hls_to_rgb(h % 1, lightness, max(0.0, min(1.0, saturation)))
        return f"#{round(r * 255):02x}{round(g * 255):02x}{round(b * 255):02x}"

    s = max(0.55, min(0.85, sat))
    yellowish = 0.08 < hue < 0.22  # the yellow play button would disappear on a yellow background
    accent = hex_(0.55, 0.85)
    return {
        "accent": accent,
        "on-accent": "#1b1b1b" if luminance(accent) > 0.4 else "#ffffff",  # readable text on buttons
        "np-top": hex_(0.40, s),
        "np-mid": hex_(0.32, s),
        "np-bottom": hex_(0.22, s),
        "glow": hex_(0.55, 0.9, hue + 0.05),
        "tint": hex_(0.12, 0.35),
        "control": "#ffffff" if yellowish else DEFAULT_THEME["control"],
    }


def luminance(hex_color: str) -> float:
    """Relative luminance (0 = black, 1 = white) as defined by WCAG."""
    channels = [int(hex_color[i : i + 2], 16) / 255 for i in (1, 3, 5)]
    r, g, b = (c / 12.92 if c <= 0.03928 else ((c + 0.055) / 1.055) ** 2.4 for c in channels)
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def genre_page(genre: str) -> dict[str, list[dict]] | None:
    """Sections of a YouTube Music genre page ("Songs", "Featured playlists", ...), or None."""
    categories = yt.get_mood_categories()
    params = next(
        (c["params"] for cats in categories.values() for c in cats if c["title"].lower() == genre.lower()), None
    )
    if not params:
        return None
    # ytmusicapi's get_mood_playlists() crashes on genre pages that also contain song cards,
    # so fetch the page directly and parse it the way get_home() parses the home feed
    response = yt._send_request("browse", {"browseId": "FEmusic_moods_and_genres_category", "params": params})
    return {s["title"]: s["contents"] for s in parse_mixed_content(nav(response, SINGLE_COLUMN_TAB + SECTION_LIST))}


def build_genre_home(genre: str) -> dict | None:
    page = genre_page(genre)
    if not page:
        return None
    featured = [p for p in page.get("Featured playlists", []) if p.get("playlistId")]
    mixes = [to_mix(p, f"{genre} playlist") for p in featured[:10]]
    new_list = next((p for p in featured if "new" in p["title"].lower()), None)
    hits = next((p for p in featured if "hit" in p["title"].lower()), None)

    new = playlist_tracks(new_list["playlistId"], 25)[:15] if new_list else []
    pool = [to_track(s) for s in page.get("Songs", []) if s.get("videoId")]
    if hits:
        pool += playlist_tracks(hits["playlistId"])
    return {"genre": genre, "pool": dedupe(pool), "new": new, "mixes": mixes}


def build_feed_home() -> dict:
    """Fallback: the regular YouTube Music home feed."""
    pool: list[dict] = []
    mixes: list[dict] = []
    for section in yt.get_home(limit=6):
        for item in section.get("contents", []):
            if item.get("videoId"):
                pool.append(to_track(item))
            elif item.get("playlistId") and len(mixes) < 10:
                mixes.append(to_mix(item, section["title"]))
    # the feed doesn't always include a song section; borrow songs from the first playlist instead
    if len(pool) < 10 and mixes:
        pool += playlist_tracks(mixes[0]["playlistId"])
    return {"genre": None, "pool": dedupe(pool), "new": [], "mixes": mixes}


def build_home() -> dict:
    try:
        data = build_genre_home(GENRE) if GENRE else None
        if GENRE and not data:
            log.warning("YouTube Music offered no %r genre page; using the home feed", GENRE)
    except Exception:
        log.exception("Could not build the %r genre home; using the home feed", GENRE)
        data = None  # genre page changed or unavailable; the home feed still works
    data = data or build_feed_home()
    cover = next((t["thumbnail"] for t in data["new"] + data["pool"] if t["thumbnail"]), None)
    try:
        data["theme"] = theme_from_cover(cover) if cover else DEFAULT_THEME
    except Exception:
        data["theme"] = DEFAULT_THEME
    return data


@app.get("/api/home")
def home() -> dict:
    """Home page: new releases, playlists, a colour theme, and a fresh mix of popular songs per visit."""
    data = _home_cache["data"]
    if not data or time.time() - _home_cache["at"] > HOME_TTL:
        try:
            data = build_home()
            _home_cache.update(at=time.time(), data=data)
        except Exception as e:
            if not data:
                raise HTTPException(502, f"Could not load the home page: {e}") from e
    pool = data["pool"]
    return {
        "genre": data["genre"],
        "popular": random.sample(pool, min(20, len(pool))),  # a different mix on every visit
        "new": data["new"],
        "mixes": data["mixes"],
        "theme": data["theme"],
    }


@app.get("/api/search")
def search(q: str = Query(min_length=1, max_length=200)) -> list[dict]:
    try:
        results = yt.search(q, filter="songs", limit=20)
    except Exception as e:
        raise HTTPException(502, f"Search failed: {e}") from e
    return [to_track(r) for r in results if r.get("videoId") and r.get("isAvailable", True)]


@lru_cache(maxsize=512)
def _suggestions(q: str) -> tuple[str, ...]:
    return tuple(yt.get_search_suggestions(q)[:8])


@app.get("/api/suggest")
def suggest(q: str = Query(min_length=1, max_length=100)) -> list[str]:
    """Search suggestions while typing, as YouTube Music shows them."""
    try:
        return list(_suggestions(q.strip().lower()))
    except Exception:
        return []  # suggestions are optional; never block searching


@app.get("/api/theme")
def theme(url: str = Query(min_length=1, max_length=1000)) -> dict:
    """Colour theme for a song's cover, so the app's look follows what's playing."""
    parsed = urlparse(url)
    # only YouTube's own image servers: this endpoint must not fetch arbitrary URLs
    if parsed.scheme != "https" or not (parsed.hostname or "").endswith((".googleusercontent.com", ".ytimg.com")):
        raise HTTPException(400, "Not a YouTube cover image")
    try:
        return theme_from_cover(url)
    except Exception:
        return DEFAULT_THEME


@app.get("/api/queue")
def queue(videoId: str | None = None, playlistId: str | None = None) -> list[dict]:
    """Songs for a playlist, or a radio of similar songs for a single song."""
    if not videoId and not playlistId:
        raise HTTPException(400, "Pass videoId or playlistId")
    try:
        playlist = yt.get_watch_playlist(videoId=videoId, playlistId=playlistId, limit=50)
    except Exception as e:
        raise HTTPException(502, f"Could not load songs: {e}") from e
    return [to_track(t) for t in playlist.get("tracks", []) if t.get("videoId")]


@app.get("/api/alternatives/{video_id}")
def alternatives(
    video_id: str,
    title: str = Query(min_length=1, max_length=300),
    artists: str = Query("", max_length=300),
) -> list[str]:
    """Other uploads of the same song, for when the owner blocks one from playing in embedded players.

    Audio uploads ("songs", a still image in the player) come first because they use far less data
    than music videos. Covers, remixes etc. by other people are skipped.
    """
    try:
        found = yt.search(f"{title} {artists}", filter="songs", limit=5)
        found += yt.search(f"{title} {artists}", filter="videos", limit=5)
    except Exception as e:
        raise HTTPException(502, f"Search failed: {e}") from e

    def squash(s: str) -> str:  # "Yuvan Shankar Raja" and "Yuvanshankar Raja" should match
        return re.sub(r"\W+", "", s.lower())

    # "Barsaat (From "Film")" -> "barsaat": skip results that are a different song
    base = re.sub(r"\s*[(\[].*", "", title).strip().lower()
    wanted = {squash(a) for a in artists.split(",") if a.strip()}
    ids: list[str] = []
    for r in found:
        vid = r.get("videoId")
        name = (r.get("title") or "").lower()
        if not vid or vid == video_id or vid in ids or base not in name:
            continue
        if any(word in name and word not in title.lower() for word in NOT_THE_SAME_SONG):
            continue
        by = {squash(a["name"]) for a in r.get("artists") or []}
        if wanted and not (wanted & by or any(a in squash(name) for a in wanted)):
            continue
        ids.append(vid)
    return ids[:5]


@lru_cache(maxsize=256)
def _lyrics(video_id: str) -> dict:
    browse_id = yt.get_watch_playlist(videoId=video_id, limit=1).get("lyrics")
    found = yt.get_lyrics(browse_id, timestamps=True) if browse_id else None
    if not found or not found.get("lyrics"):
        return {"synced": False, "lines": [], "source": None}
    if found.get("hasTimestamps"):
        lines = [{"t": line.start_time, "text": line.text} for line in found["lyrics"]]
    else:
        lines = [{"t": None, "text": text} for text in found["lyrics"].splitlines()]
    return {"synced": bool(found.get("hasTimestamps")), "lines": lines, "source": found.get("source")}


@app.get("/api/lyrics/{video_id}")
def lyrics(video_id: str) -> dict:
    try:
        return _lyrics(video_id)
    except Exception:
        return {"synced": False, "lines": [], "source": None}


# Locally FastAPI serves the page. On Vercel, public/ is served by the CDN and isn't bundled with
# this function, so mounting it there would crash on import.
if STATIC_DIR.is_dir():
    app.mount("/", StaticFiles(directory=STATIC_DIR, html=True), name="static")
