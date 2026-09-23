# JanaTunes

A small web music player: a welcome screen, a home screen with featured playlists and popular songs,
search, and a now-playing screen with synced lyrics, shuffle, repeat and likes. After a song, the queue
keeps going with similar songs (like YouTube Music's radio). Works on phones and computers.

## Personalise

- `public/config.js`: the app name and the listener's name ("Hi, <name>" on the home screen).
- `YTM_GENRE` environment variable: the YouTube Music genre the home screen is built from
  (default `Tamil`; others include `Hindi`, `Telugu`, `Malayalam`, `Kannada`, `Punjabi`).
  It provides the newest release, the "New … Songs" row, the playlists, and the Popular Songs pool
  (a random 20 on every visit). Set it to an empty value to use the general YouTube Music home feed.
- `YTM_LOCATION` environment variable: the country (default `IN`). Genres differ by country.

The app's colours come from album covers: the newest release on the home screen, then the song
that's playing, fading between them.

Likes and recently played songs are saved in the listener's browser.

- **Finding songs:** [ytmusicapi](https://github.com/sigma67/ytmusicapi) (backend, `app.py`)
- **Playing songs:** YouTube's official embedded player (frontend, `public/`)

## Run it on your computer

```bash
uv run uvicorn app:app --reload
# or, without uv:
pip install -r requirements.txt
uvicorn app:app --reload
```

Open http://localhost:8000 (not `127.0.0.1` or your computer's IP address; see "Good to know").

## Put it online with Vercel

Vercel runs the Python backend (`app.py`) as a serverless function and serves `public/` from its CDN.
Netlify doesn't work for this app: it can't run a Python backend.

1. Sign in at [vercel.com](https://vercel.com) with GitHub.
2. **Add New → Project** → import this repository. Vercel detects the FastAPI app; keep the defaults.
3. Optional, under **Environment Variables**: `YTM_GENRE` and `YTM_LOCATION` (see "Personalise").
4. **Deploy**, then open the `https://….vercel.app` link.

Every push to the main branch deploys again automatically.

On a phone, open the link and choose **Add to Home Screen** so it opens like an app.

The first visit after a quiet spell is slower (a few seconds) while the server starts up and fetches
the home page from YouTube Music.

## Good to know

- **Open it as `http://localhost:8000`, not `127.0.0.1` or `192.168.x.x`.** Many labels block their songs
  in players on numeric addresses (YouTube error 150), so they'd be skipped. The app switches from
  `127.0.0.1` to `localhost` by itself. On other devices, use a real web address (hosting or a tunnel).
- If a song is still blocked, the player tries another upload of the same song before skipping it.
- Playback uses YouTube's embedded player, which always streams video too (about 5 MB per minute at
  480p). The player sits hidden behind the album cover; YouTube's player can't play sound on its own.
- Phones usually pause playback when the screen is locked or the browser is in the background.
  That's a browser limitation for embedded YouTube players.
- On iPhone, the very first song may need a tap on the cover to start.
- Keyboard: **Space** = play/pause.
