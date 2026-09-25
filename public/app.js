// Front end for the music player.
// Songs come from our backend (/api/...), playback uses YouTube's IFrame Player API.

// Many labels block their songs in players on numeric addresses (error 150), but allow "localhost",
// which is the same computer, so switch to it.
// The browser keeps likes and history separately per address, so carry them over in the URL.
if (["127.0.0.1", "0.0.0.0", "[::1]"].includes(location.hostname)) {
  let carry = "";
  try {
    const saved = { liked: JSON.parse(localStorage.getItem("liked")) || [], recent: JSON.parse(localStorage.getItem("recent")) || [] };
    if (saved.liked.length || saved.recent.length) carry = `#carry=${encodeURIComponent(JSON.stringify(saved))}`;
    localStorage.removeItem("liked"); // moved, not copied: later changes on localhost must stick
    localStorage.removeItem("recent");
  } catch {}
  location.replace(location.href.replace(location.hostname, "localhost").replace(/#.*$/, "") + carry);
}

if (location.hash.startsWith("#carry=")) {
  try {
    const carried = JSON.parse(decodeURIComponent(location.hash.slice("#carry=".length)));
    for (const key of ["liked", "recent"]) {
      const here = JSON.parse(localStorage.getItem(key)) || [];
      const ids = new Set(here.map((t) => t.videoId));
      const merged = [...here, ...(carried[key] || []).filter((t) => !ids.has(t.videoId))];
      localStorage.setItem(key, JSON.stringify(key === "recent" ? merged.slice(0, 20) : merged));
    }
  } catch {}
  history.replaceState(null, "", location.pathname + location.search);
}

const CFG = { appName: "Music", listenerName: "", ...(window.PLAYER_CONFIG || {}) };
const CARD_COLORS = ["#c8da5c", "#c7a6f7", "#ffb48f", "#8fd6f5", "#f7a8c8"];
const DESKTOP = window.matchMedia("(min-width: 1024px)");

const $ = (sel) => document.querySelector(sel);
const $$ = (sel) => document.querySelectorAll(sel);

// localStorage can be unavailable (private mode etc.), so never let it break the app
const store = {
  get(key, fallback) {
    try {
      return JSON.parse(localStorage.getItem(key)) ?? fallback;
    } catch {
      return fallback;
    }
  },
  set(key, value) {
    try {
      localStorage.setItem(key, JSON.stringify(value));
    } catch {}
  },
};

const state = {
  player: null,
  ready: false,
  pendingId: null, // a video requested before the player finished loading
  queue: [],
  index: -1,
  token: 0, // bumps whenever a new queue starts, so stale responses are ignored
  extending: false,
  seeking: false,
  shuffle: store.get("shuffle", false),
  repeatOne: store.get("repeatOne", false),
  volume: store.get("volume", 100),
  lyrics: null,
  lyricIdx: -1,
  liked: store.get("liked", []),
  recent: store.get("recent", []),
  home: null,
  overlays: [], // open overlays (search, now playing), mirrored in browser history
  menuTrack: null,
  playAs: new Map(), // videoId -> another upload of the same song that is allowed to play here
  alt: { for: null, ids: [] }, // alternatives being tried for the current song
  themes: new Map(), // cover URL -> colour theme
  library: null, // "liked" or "recent" while that list is open
};

// ---------- helpers ----------

async function getJSON(url) {
  const res = await fetch(url);
  if (!res.ok) {
    const body = await res.json().catch(() => ({}));
    throw new Error(typeof body.detail === "string" ? body.detail : `Request failed (${res.status})`);
  }
  return res.json();
}

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  return e;
}

function img(src, cls) {
  const i = el("img", cls);
  i.alt = "";
  i.loading = "lazy";
  if (!src) return i;
  // Google's image server rate-limits bursts: retry once, then show the plain tile instead of a broken icon
  i.addEventListener("error", () => {
    if (i.dataset.retried) return i.removeAttribute("src");
    i.dataset.retried = "1";
    setTimeout(() => (i.src = src), 2000);
  });
  i.src = src;
  return i;
}

const icon = (name) => `<svg class="i"><use href="#i-${name}"/></svg>`;

function fmtTime(sec) {
  sec = Math.max(0, Math.floor(sec || 0));
  return `${Math.floor(sec / 60)}:${String(sec % 60).padStart(2, "0")}`;
}

function shuffled(arr) {
  const a = arr.slice();
  for (let i = a.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [a[i], a[j]] = [a[j], a[i]];
  }
  return a;
}

let toastTimer;
function toast(msg, action) {
  const t = $("#toast");
  t.replaceChildren(msg);
  if (action) {
    const btn = el("button", "toast-action", action.label);
    btn.addEventListener("click", () => {
      action.run();
      t.classList.remove("show");
    });
    t.append(btn);
  }
  t.classList.toggle("actionable", !!action);
  t.classList.add("show");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.remove("show"), action ? 5000 : 2600);
}

const current = () => state.queue[state.index];
const isLiked = (t) => state.liked.some((x) => x.videoId === t.videoId);
const enc = encodeURIComponent;

// ---------- song rows ----------

function trackRow(track, onPlay) {
  const li = el("li", "row");
  li.dataset.vid = track.videoId;
  if (current()?.videoId === track.videoId) li.classList.add("current");

  const text = el("div", "row-text");
  text.append(el("div", "row-title", track.title), el("div", "row-sub", track.artists));

  const more = el("button", "round ghost small");
  more.innerHTML = icon("more");
  more.setAttribute("aria-label", `More options for ${track.title}`);
  more.addEventListener("click", (e) => {
    e.stopPropagation();
    openMenu(track);
  });

  li.append(img(track.thumbnail), text, more);
  li.addEventListener("click", onPlay);
  return li;
}

function fillRows(list, tracks, onPlay) {
  list.replaceChildren(...tracks.map((t, i) => trackRow(t, () => onPlay(i, t))));
}

function markCurrent() {
  const vid = current()?.videoId;
  $$("[data-vid]").forEach((r) => r.classList.toggle("current", r.dataset.vid === vid));
}

// Square cover card for horizontal rows
function songCard(track, onPlay) {
  const card = el("button", "card");
  card.dataset.vid = track.videoId;
  if (current()?.videoId === track.videoId) card.classList.add("current");
  card.append(img(track.thumbnail), el("div", "row-title", track.title), el("div", "row-sub", track.artists));
  card.addEventListener("click", onPlay);
  return card;
}

// ---------- theme ----------

// The app's colours come from an album cover: the newest release on the home screen,
// then whatever song is playing. style.css fades between them.
function applyTheme(theme) {
  if (!theme) return;
  for (const [name, value] of Object.entries(theme)) document.documentElement.style.setProperty(`--${name}`, value);
}

// The blurred cover behind the glass; fades to the new cover once it has loaded
function setAmbient(url) {
  const art = $("#ambient-art");
  if (!url || art.dataset.src === url) return;
  art.dataset.src = url;
  const next = new Image();
  next.onload = () => {
    art.classList.add("fading");
    setTimeout(() => {
      art.src = url;
      art.classList.remove("fading");
    }, 450);
  };
  next.src = url;
}

async function loadSongTheme(track) {
  const url = track.thumbnail;
  if (!url) return;
  let theme = state.themes.get(url);
  if (!theme) {
    try {
      theme = await getJSON(`/api/theme?url=${enc(url)}`);
    } catch {
      return;
    }
    state.themes.set(url, theme);
  }
  if (current() === track) applyTheme(theme);
}

// ---------- home ----------

function greeting() {
  const h = new Date().getHours();
  return h < 12 ? "Good Morning" : h < 17 ? "Good Afternoon" : "Good Evening";
}

// A different quote from config.js on every visit, never the same one twice in a row
function pickQuote() {
  const quotes = CFG.quotes || [];
  if (!quotes.length) return "";
  let i = Math.floor(Math.random() * quotes.length);
  if (quotes.length > 1 && i === store.get("lastQuote", -1)) i = (i + 1) % quotes.length;
  store.set("lastQuote", i);
  return quotes[i];
}

function renderHeader() {
  const name = (CFG.listenerName || "").trim();
  $$(".js-avatar").forEach((a) => (a.textContent = (name || CFG.appName).charAt(0).toUpperCase()));
  $("#hello-title").textContent = name ? `${greeting()}, ${name}` : greeting();
  $("#hello-quote").textContent = pickQuote();
  $$(".app-name").forEach((e) => (e.textContent = CFG.appName));
  document.title = CFG.appName;
}

async function loadHome() {
  const status = $("#home-status");
  status.hidden = false;
  status.disabled = true;
  status.textContent = "Loading music…";
  try {
    state.home = await getJSON("/api/home");
    status.hidden = true;
  } catch (err) {
    status.disabled = false;
    status.textContent = `Couldn't load music (${err.message}). Tap to try again.`;
    return;
  }
  if (!current()) {
    applyTheme(state.home.theme);
    setAmbient(state.home.new?.[0]?.thumbnail || state.home.popular?.[0]?.thumbnail);
  }
  store.set("theme", state.home.theme); // so the next visit opens in these colours
  renderHero();
  renderNew();
  renderMixes();
  renderPopular();
  renderCollage();
}

function renderHero() {
  const t = state.home?.new?.[0];
  $("#hero").hidden = !t;
  if (!t) return;
  $("#hero-art").src = t.thumbnail || "";
  $("#hero-title").textContent = t.title;
  $("#hero-artist").textContent = t.artists;
  $("#hero-label").textContent = state.home.genre ? `New ${state.home.genre} release` : "New release";
}

function renderNew() {
  const songs = state.home?.new || [];
  $("#new-shelf").hidden = !songs.length;
  $("#new-title").textContent = state.home.genre ? `New ${state.home.genre} Songs` : "New Songs";
  $("#new-songs").replaceChildren(...songs.map((t, i) => songCard(t, () => playList(songs, i))));
}

function mixCard(mix, i) {
  const card = el("article", "mix");
  card.style.setProperty("--card", CARD_COLORS[i % CARD_COLORS.length]);

  const text = el("div", "mix-text");
  text.append(el("h3", "", mix.title), el("p", "", mix.subtitle || ""));

  const play = el("button", "round red");
  play.innerHTML = icon("play");
  play.setAttribute("aria-label", `Play ${mix.title}`);

  card.append(text, img(mix.thumbnail, "mix-art"), play);
  card.addEventListener("click", mix.onOpen || mix.onPlay);
  play.addEventListener("click", (e) => {
    e.stopPropagation();
    mix.onPlay();
  });
  return card;
}

// Spotify-style shortcut tile for the top of the home screen on computers
function quickTile(mix) {
  const tile = el("button", "tile");
  const play = el("span", "round red small");
  play.innerHTML = icon("play");
  tile.append(img(mix.thumbnail), el("span", "tile-title", mix.title), play);
  tile.addEventListener("click", mix.onOpen || mix.onPlay);
  play.addEventListener("click", (e) => {
    e.stopPropagation();
    mix.onPlay();
  });
  return tile;
}

function renderMixes() {
  const cards = [];
  const n = state.liked.length;
  if (n) {
    cards.push({
      title: "Your Likes",
      subtitle: `${n} song${n === 1 ? "" : "s"} you loved`,
      thumbnail: state.liked[0].thumbnail,
      onPlay: () => playList(state.liked, 0),
      onOpen: () => openLibrary("liked"),
    });
  }
  for (const m of state.home?.mixes || []) cards.push({ ...m, onPlay: () => playPlaylist(m) });
  $("#mixes").replaceChildren(...cards.map(mixCard));
  $("#quick").replaceChildren(...cards.slice(0, 8).map(quickTile));
  $("#side-liked-count").textContent = `Playlist • ${n} song${n === 1 ? "" : "s"}`;
}

function renderPopular() {
  const popular = state.home?.popular || [];
  $("#popular-panel").hidden = !popular.length;
  $("#popular-sub").textContent = state.home.genre
    ? `Popular ${state.home.genre} songs, a fresh mix every visit`
    : "Trending picks on YouTube Music right now";
  fillRows($("#popular"), popular, (i) => playList(popular, i));
}

function renderRecent() {
  $("#recent-panel").hidden = !state.recent.length;
  $("#side-recent-head").hidden = !state.recent.length;
  $("#recent-all").hidden = state.recent.length <= 8;
  fillRows($("#recent"), state.recent.slice(0, 8), (i, t) => playRadio(t));
  fillRows($("#side-recent"), state.recent, (i, t) => playRadio(t));
  renderLibrary();
}

// ---------- library: Liked Songs / Recently Played ----------

const libraryTracks = () => (state.library === "liked" ? state.liked : state.recent);

function openLibrary(kind) {
  state.library = kind;
  renderLibrary();
  openOverlay("library");
  $("#library").scrollTop = 0;
}

function renderLibrary() {
  if (!state.library) return;
  const liked = state.library === "liked";
  const tracks = libraryTracks();
  const n = tracks.length;
  $("#library-title").textContent = liked ? "Liked Songs" : "Recently Played";
  $("#library-sub").textContent = `${n} song${n === 1 ? "" : "s"}`;
  $("#library-cover").className = `lib-cover ${liked ? "liked-tile" : "recent-tile"}`;
  $("#library-cover").innerHTML = icon(liked ? "heart" : "clock");
  $("#library-play").disabled = $("#library-shuffle").disabled = !n;
  $("#library-clear").hidden = liked || !n;
  $("#library-empty").hidden = n > 0;
  $("#library-empty").textContent = liked ? "Tap ♡ on any song to save it here." : "Songs you play will show up here.";
  fillRows($("#library-list"), tracks, (i) => playList(libraryTracks(), i));
}

function clearRecent() {
  const before = state.recent;
  state.recent = [];
  store.set("recent", []);
  renderRecent();
  toast("Recently played cleared", {
    label: "Undo",
    run: () => {
      state.recent = before;
      store.set("recent", before);
      renderRecent();
    },
  });
}

function removeRecent(track) {
  state.recent = state.recent.filter((x) => x.videoId !== track.videoId);
  store.set("recent", state.recent);
  renderRecent();
  toast("Removed from recently played");
}

function renderCollage() {
  const arts = [...(state.home?.new || []), ...(state.home?.popular || []), ...(state.home?.mixes || [])]
    .map((t) => t.thumbnail)
    .filter(Boolean);
  if (!arts.length) return;
  $("#collage").replaceChildren(...Array.from({ length: 20 }, (_, i) => img(arts[i % arts.length])));
}

// ---------- queue & playback ----------

function load(videoId) {
  if (state.ready) state.player.loadVideoById(videoId);
  else state.pendingId = videoId;
}

function playIndex(i) {
  if (i < 0 || i >= state.queue.length) return;
  state.index = i;
  const t = current();
  state.alt = { for: null, ids: [] };
  load(state.playAs.get(t.videoId) || t.videoId);
  loadSongTheme(t);
  addRecent(t);
  renderNow();
  loadLyrics(t);
}

// Play a list of songs starting at position i.
function playList(tracks, i = 0) {
  if (!tracks.length) return;
  state.token++;
  let q = tracks.slice();
  if (state.shuffle) {
    const [first] = q.splice(i, 1);
    q = [first, ...shuffled(q)];
    i = 0;
  }
  state.queue = q;
  playIndex(i);
  openOverlay("now");
}

// Play one song, then keep going with YouTube Music's similar songs (a radio).
async function playRadio(track) {
  const token = ++state.token;
  state.queue = [track];
  playIndex(0);
  openOverlay("now");
  try {
    const more = await getJSON(`/api/queue?videoId=${enc(track.videoId)}`);
    if (token !== state.token) return; // another song was picked meanwhile
    const added = state.queue.slice(1); // keep anything queued meanwhile
    const seen = new Set([track.videoId, ...added.map((t) => t.videoId)]);
    let fresh = more.filter((t) => !seen.has(t.videoId));
    if (state.shuffle) fresh = shuffled(fresh);
    state.queue = [track, ...added, ...fresh];
    renderUpNext();
  } catch (err) {
    toast(err.message);
  }
}

async function playPlaylist(mix) {
  const token = ++state.token;
  toast(`Loading “${mix.title}”…`);
  try {
    const tracks = await getJSON(`/api/queue?playlistId=${enc(mix.playlistId)}`);
    if (token !== state.token) return;
    if (!tracks.length) return toast("This playlist is empty");
    playList(tracks, 0);
  } catch (err) {
    toast(err.message);
  }
}

function playNext(track) {
  if (!current()) return playRadio(track);
  state.queue.splice(state.index + 1, 0, track);
  renderUpNext();
  toast(`“${track.title}” will play next`);
}

function addToQueue(track) {
  if (!current()) return playRadio(track);
  state.queue.push(track);
  renderUpNext();
  toast(`Added “${track.title}” to the queue`);
}

// When the queue runs out, keep the music going with songs similar to the last one.
async function extendQueue() {
  const last = state.queue[state.queue.length - 1];
  if (!last || state.extending) return false;
  state.extending = true;
  try {
    const more = await getJSON(`/api/queue?videoId=${enc(last.videoId)}`);
    const seen = new Set(state.queue.map((t) => t.videoId));
    const fresh = more.filter((t) => !seen.has(t.videoId));
    state.queue.push(...fresh);
    return fresh.length > 0;
  } catch {
    return false;
  } finally {
    state.extending = false;
  }
}

async function next() {
  if (!current()) return;
  if (state.index >= state.queue.length - 1 && !(await extendQueue())) {
    toast("End of queue");
    return;
  }
  playIndex(state.index + 1);
}

function prev() {
  // like most players: restart the song unless we're near its start
  if (state.ready && state.player.getCurrentTime() > 3) state.player.seekTo(0, true);
  else if (state.index > 0) playIndex(state.index - 1);
}

function onEnded() {
  if (state.repeatOne) {
    state.player.seekTo(0, true);
    state.player.playVideo();
  } else {
    next();
  }
}

// 101/150 mean the owner blocks this upload from embedded players (often only on some sites).
// Another upload of the same song, e.g. the official video, usually plays, so try those first.
async function handlePlayError(code) {
  const t = current();
  if (!t) return;
  if (code === 101 || code === 150) {
    state.playAs.delete(t.videoId);
    if (state.alt.for !== t) {
      state.alt = { for: t, ids: [] };
      try {
        state.alt.ids = await getJSON(
          `/api/alternatives/${enc(t.videoId)}?title=${enc(t.title)}&artists=${enc(t.artists)}`
        );
      } catch {}
    }
    if (current() !== t) return;
    const alt = state.alt.ids.shift();
    if (alt) {
      state.playAs.set(t.videoId, alt);
      load(alt);
      return;
    }
  }
  toast(`Can't play “${t.title}” here, skipping`);
  setTimeout(() => current() === t && next(), 1200);
}

// ---------- Android app: background playback + lock-screen controls ----------

// Inside the Android app (mobile/), the NativeMedia plugin shows the song on the lock screen and in a
// notification, and keeps the app playing in the background. In a normal browser this is null.
const NativeMedia = (() => {
  const cap = window.Capacitor;
  if (!cap?.isNativePlatform?.()) return null;
  return cap.Plugins?.NativeMedia || cap.registerPlugin?.("NativeMedia") || null;
})();

function syncNativeMedia() {
  const t = current();
  if (!NativeMedia || !t || !state.ready) return;
  NativeMedia.update({
    title: t.title,
    artist: t.artists,
    artwork: t.thumbnail || "",
    playing: isPlaying(),
    position: state.player.getCurrentTime() || 0,
    duration: state.player.getDuration() || 0,
  }).catch(() => {});
}

NativeMedia?.addListener("mediaAction", ({ action, position }) => {
  if (!current() || !state.ready) return togglePlay();
  if (action === "play") state.player.playVideo();
  else if (action === "pause") state.player.pauseVideo();
  else if (action === "next") next();
  else if (action === "previous") prev();
  else if (action === "seek") {
    state.player.seekTo(position, true);
    setTimeout(syncNativeMedia, 300);
  }
});

const isPlaying = () =>
  state.ready && [YT.PlayerState.PLAYING, YT.PlayerState.BUFFERING].includes(state.player.getPlayerState());

function togglePlay() {
  if (!current()) {
    const popular = state.home?.popular || [];
    if (popular.length) playList(popular, 0);
    return;
  }
  if (!state.ready) return;
  if (isPlaying()) state.player.pauseVideo();
  else state.player.playVideo();
}

function updatePlayButtons() {
  const playing = isPlaying();
  $$(".js-play").forEach((b) => {
    b.innerHTML = icon(playing ? "pause" : "play");
    b.setAttribute("aria-label", playing ? "Pause" : "Play");
  });
}

function toggleShuffle() {
  state.shuffle = !state.shuffle;
  store.set("shuffle", state.shuffle);
  if (state.shuffle && current()) {
    const upcoming = state.queue.slice(state.index + 1);
    state.queue = [...state.queue.slice(0, state.index + 1), ...shuffled(upcoming)];
    renderUpNext();
  }
  renderModes();
  toast(state.shuffle ? "Shuffle on" : "Shuffle off");
}

function toggleRepeat() {
  state.repeatOne = !state.repeatOne;
  store.set("repeatOne", state.repeatOne);
  renderModes();
  toast(state.repeatOne ? "Repeating this song" : "Repeat off");
}

function renderModes() {
  $$(".js-shuffle").forEach((b) => {
    b.classList.toggle("on", state.shuffle);
    b.setAttribute("aria-pressed", String(state.shuffle));
  });
  $$(".js-repeat").forEach((b) => {
    b.classList.toggle("on", state.repeatOne);
    b.setAttribute("aria-pressed", String(state.repeatOne));
  });
}

// ---------- likes & history ----------

function toggleLike(track) {
  if (isLiked(track)) {
    state.liked = state.liked.filter((x) => x.videoId !== track.videoId);
    toast("Removed from Liked Songs");
  } else {
    state.liked.unshift(track);
    toast("Added to Liked Songs");
  }
  store.set("liked", state.liked);
  renderLike();
  renderMixes();
  renderLibrary();
}

function renderLike() {
  const t = current();
  const liked = !!t && isLiked(t);
  $$(".js-like").forEach((b) => {
    b.classList.toggle("on", liked);
    b.setAttribute("aria-pressed", String(liked));
  });
}

function addRecent(track) {
  state.recent = [track, ...state.recent.filter((x) => x.videoId !== track.videoId)].slice(0, 20);
  store.set("recent", state.recent);
  renderRecent();
}

// ---------- now playing ----------

function renderNow() {
  const t = current();
  if (!t) return;
  $("#now-title").textContent = t.title;
  $("#now-artist").textContent = t.artists;
  $("#art-empty").hidden = true;
  $("#art-img").src = t.thumbnail || "";
  setAmbient(t.thumbnail);
  $("#mini").hidden = false;
  $("#mini-art").src = t.thumbnail || "";
  $("#mini-title").textContent = t.title;
  $("#mini-artist").textContent = t.artists;
  $("#bar-art").hidden = false;
  $("#bar-like").hidden = false;
  $("#bar-art").src = t.thumbnail || "";
  $("#bar-title").textContent = t.title;
  $("#bar-artist").textContent = t.artists;
  document.title = `${t.title} · ${t.artists}`;
  renderLike();
  renderUpNext();
  markCurrent();
}

function renderUpNext() {
  const start = state.index + 1;
  const items = state.queue.slice(start, start + 40);
  $("#upnext-title").hidden = !items.length;
  fillRows($("#upnext"), items, (i) => playIndex(start + i));
}

// ---------- lyrics ----------

async function loadLyrics(track) {
  state.lyrics = null;
  state.lyricIdx = -1;
  renderLyrics();
  let lyrics;
  try {
    lyrics = await getJSON(`/api/lyrics/${enc(track.videoId)}`);
  } catch {
    lyrics = { synced: false, lines: [] };
  }
  if (current()?.videoId !== track.videoId) return;
  state.lyrics = lyrics;
  renderLyrics();
}

function renderLyrics() {
  const box = $("#lyrics");
  const l = state.lyrics;
  if (!l || !l.lines.length) {
    box.className = "lyrics none";
    box.textContent = !l ? "Loading lyrics…" : current()?.album || "No lyrics for this song";
    return;
  }
  box.className = `lyrics ${l.synced ? "synced" : "plain"}`;
  const ul = el("ul");
  l.lines.forEach((line) => {
    const li = el("li", "", line.text || "♪");
    if (l.synced) li.addEventListener("click", () => state.ready && state.player.seekTo(line.t / 1000, true));
    ul.append(li);
  });
  box.replaceChildren(ul);
  box.scrollTop = 0;
  if (l.synced) centerLyric(0);
}

function centerLyric(i) {
  const box = $("#lyrics");
  const li = box.querySelectorAll("li")[i];
  if (!li) return;
  const offset = box.clientHeight / 2 - li.offsetTop - li.offsetHeight / 2;
  box.firstChild.style.transform = `translateY(${offset}px)`;
}

function syncLyrics(ms) {
  const l = state.lyrics;
  if (!l?.synced) return;
  let i = -1;
  while (i + 1 < l.lines.length && l.lines[i + 1].t <= ms) i++;
  if (i === state.lyricIdx) return;
  state.lyricIdx = i;
  $$("#lyrics li").forEach((li, n) => li.classList.toggle("on", n === i));
  centerLyric(Math.max(0, i));
}

// ---------- overlays (search, now playing) with back-button support ----------

function showOverlay(name, on) {
  if (name === "now") {
    $("#now").classList.toggle("open", on);
    $("#now").setAttribute("aria-hidden", String(!on && !DESKTOP.matches));
    // lyric positions depend on layout, which only exists while visible
    if (on && state.lyrics?.synced) requestAnimationFrame(() => centerLyric(Math.max(0, state.lyricIdx)));
  } else {
    // search / library screens: whichever was opened last sits on top
    if (on) $(`#${name}`).style.zIndex = String(3 + state.overlays.length);
    $(`#${name}`).classList.toggle("active", on);
    if (name === "search" && on && !DESKTOP.matches) setTimeout(() => $("#search-input").focus(), 50);
    if (name === "library" && !on) state.library = null;
  }
}

function openOverlay(name) {
  // on computers the now-playing panel is always on screen
  if (name === "now" && DESKTOP.matches) return;
  if (state.overlays.includes(name)) return;
  state.overlays.push(name);
  showOverlay(name, true);
  history.pushState({ depth: state.overlays.length }, "");
}

function closeOverlay() {
  if (state.overlays.length) history.back();
}

window.addEventListener("popstate", (e) => {
  closeMenu();
  const depth = e.state?.depth ?? 0;
  while (state.overlays.length > depth) showOverlay(state.overlays.pop(), false);
});

DESKTOP.addEventListener("change", () => {
  $("#now").setAttribute("aria-hidden", String(!DESKTOP.matches && !$("#now").classList.contains("open")));
  if (state.lyrics?.synced) requestAnimationFrame(() => centerLyric(Math.max(0, state.lyricIdx)));
});

// ---------- search ----------

async function runSearch(q) {
  const status = $("#search-status");
  $("#search-heading").textContent = `Songs for “${q}”`;
  status.hidden = false;
  status.textContent = "Searching…";
  $("#results").replaceChildren();
  try {
    const results = await getJSON(`/api/search?q=${enc(q)}`);
    status.textContent = "No songs found.";
    status.hidden = results.length > 0;
    fillRows($("#results"), results, (i, t) => playRadio(t));
  } catch (err) {
    status.textContent = err.message;
  }
}

// Suggestions under a search box while typing; ↑/↓ + Enter or a click picks one.
function attachSuggestions(input, onPick) {
  const list = el("ul", "suggest");
  list.hidden = true;
  list.setAttribute("role", "listbox");
  input.setAttribute("aria-autocomplete", "list");
  input.parentElement.append(list);
  let timer;
  let seq = 0; // ignores responses for text the user has already changed
  let items = [];
  let active = -1;

  const close = () => {
    list.hidden = true;
    active = -1;
  };
  const highlight = (i) => {
    active = i;
    [...list.children].forEach((li, n) => li.classList.toggle("active", n === i));
    input.value = items[i];
  };
  const pick = (text) => {
    input.value = text;
    close();
    onPick(text);
  };

  input.addEventListener("input", () => {
    clearTimeout(timer);
    seq++;
    const q = input.value.trim();
    if (!q) return close();
    timer = setTimeout(async () => {
      const mine = ++seq;
      let found = [];
      try {
        found = await getJSON(`/api/suggest?q=${enc(q)}`);
      } catch {}
      if (mine !== seq) return;
      items = found;
      active = -1;
      list.replaceChildren(
        ...found.map((text) => {
          const li = el("li");
          li.setAttribute("role", "option");
          li.innerHTML = icon("search");
          // like YouTube: what you typed stays plain, the rest of the suggestion is bold
          const label = el("span", "ellipsis");
          if (text.startsWith(q.toLowerCase())) label.append(text.slice(0, q.length), el("b", "", text.slice(q.length)));
          else label.append(text);
          li.append(label);
          li.addEventListener("mousedown", (e) => {
            e.preventDefault(); // keep focus in the box
            pick(text);
          });
          return li;
        })
      );
      list.hidden = !found.length || document.activeElement !== input;
    }, 150);
  });

  input.addEventListener("keydown", (e) => {
    if (list.hidden || !items.length) return;
    if (e.key === "ArrowDown") {
      e.preventDefault();
      highlight((active + 1) % items.length);
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      highlight(active <= 0 ? items.length - 1 : active - 1);
    } else if (e.key === "Escape") {
      close();
    }
  });
  input.addEventListener("blur", close);
  input.form.addEventListener("submit", () => {
    clearTimeout(timer);
    seq++;
    close();
  });
}

// ---------- song options menu ----------

function openMenu(track) {
  state.menuTrack = track;
  $("#menu-art").src = track.thumbnail || "";
  $("#menu-title").textContent = track.title;
  $("#menu-artist").textContent = track.artists;
  $("#menu-like").textContent = isLiked(track) ? "Remove from Liked Songs" : "Like";
  $("#menu-unrecent").hidden = !state.recent.some((x) => x.videoId === track.videoId);
  $("#menu").hidden = false;
}

function closeMenu() {
  $("#menu").hidden = true;
}

$("#menu").addEventListener("click", (e) => {
  const btn = e.target.closest("button[data-act]");
  const t = state.menuTrack;
  if (btn && t) {
    const actions = { next: playNext, queue: addToQueue, like: toggleLike, radio: playRadio, unrecent: removeRecent };
    actions[btn.dataset.act](t);
  }
  if (btn || e.target === $("#menu")) closeMenu();
});

// ---------- YouTube player ----------

// Called by the YouTube IFrame API script once it has loaded.
window.onYouTubeIframeAPIReady = () => {
  state.player = new YT.Player("player", {
    width: 200, // YouTube's minimum size; hidden behind the cover image (see style.css)
    height: 200,
    playerVars: { playsinline: 1, controls: 0, rel: 0, disablekb: 1, iv_load_policy: 3, origin: location.origin },
    events: {
      onReady: () => {
        state.ready = true;
        state.player.setVolume(state.volume);
        if (state.pendingId) state.player.loadVideoById(state.pendingId);
        state.pendingId = null;
      },
      onStateChange: (e) => {
        updatePlayButtons();
        syncNativeMedia();
        if (e.data === YT.PlayerState.ENDED) onEnded();
      },
      onError: (e) => handlePlayError(e.data),
    },
  });
};

function setFill(range) {
  const max = Number(range.max);
  range.style.setProperty("--p", `${max > 0 ? (Number(range.value) / max) * 100 : 0}%`);
}

setInterval(() => {
  if (!state.ready || !current()) return;
  const cur = state.player.getCurrentTime() || 0;
  const dur = state.player.getDuration() || 0;
  if (!state.seeking) {
    $$(".js-seek").forEach((s) => {
      s.max = Math.floor(dur);
      s.value = Math.floor(cur);
      setFill(s);
    });
    $$(".js-cur").forEach((e) => (e.textContent = fmtTime(cur)));
  }
  $$(".js-dur").forEach((e) => (e.textContent = fmtTime(dur)));
  $("#mini-bar").style.width = `${dur ? (cur / dur) * 100 : 0}%`;
  syncLyrics(cur * 1000);
}, 250);

// ---------- wiring ----------

// every player button (now playing, mini player, player bar) says what it does in data-action
document.addEventListener("click", (e) => {
  const btn = e.target.closest("[data-action]");
  if (!btn) return;
  const actions = {
    play: togglePlay,
    next,
    prev,
    shuffle: toggleShuffle,
    repeat: toggleRepeat,
    like: () => current() && toggleLike(current()),
  };
  actions[btn.dataset.action]();
});

$$(".js-seek").forEach((range) => {
  range.addEventListener("input", () => {
    state.seeking = true;
    setFill(range);
    $$(".js-cur").forEach((e) => (e.textContent = fmtTime(range.value)));
  });
  range.addEventListener("change", () => {
    if (state.ready) state.player.seekTo(Number(range.value), true);
    state.seeking = false;
    setTimeout(syncNativeMedia, 300);
  });
});

const volume = $("#volume");
volume.value = state.volume;
setFill(volume);
volume.addEventListener("input", () => {
  state.volume = Number(volume.value);
  setFill(volume);
  store.set("volume", state.volume);
  if (state.ready) state.player.setVolume(state.volume);
});

$("#start").addEventListener("click", () => {
  store.set("welcomed", true);
  $("#welcome").classList.remove("active");
});

// big cover images: if one fails to load, show the plain background instead of a broken-image icon
for (const id of ["hero-art", "art-img", "mini-art", "bar-art", "menu-art"]) {
  $(`#${id}`).addEventListener("error", (e) => e.target.removeAttribute("src"));
}

$("#home-status").addEventListener("click", loadHome);
$("#hero").addEventListener("click", () => playList(state.home?.new || [], 0));
$("#play-popular").addEventListener("click", () => playList(state.home?.popular || [], 0));
$("#side-liked").addEventListener("click", () => openLibrary("liked"));
$("#side-recent-all").addEventListener("click", () => openLibrary("recent"));
$("#side-recent-clear").addEventListener("click", clearRecent);
$("#recent-all").addEventListener("click", () => openLibrary("recent"));
$("#library-back").addEventListener("click", closeOverlay);
$("#library-play").addEventListener("click", () => playList(libraryTracks(), 0));
$("#library-shuffle").addEventListener("click", () => playList(shuffled(libraryTracks()), 0));
$("#library-clear").addEventListener("click", clearRecent);

$("#open-search").addEventListener("click", () => openOverlay("search"));
$("#search-back").addEventListener("click", closeOverlay);
function searchOnPhone(q) {
  $("#search-input").blur(); // hides the phone keyboard
  runSearch(q);
}

function searchFromTopBar(q) {
  $("#search-input").value = q;
  openOverlay("search");
  runSearch(q);
}

$("#search-form").addEventListener("submit", (e) => {
  e.preventDefault();
  const q = $("#search-input").value.trim();
  if (q) searchOnPhone(q);
});

$("#top-search").addEventListener("submit", (e) => {
  e.preventDefault();
  const q = $("#top-search-input").value.trim();
  if (q) searchFromTopBar(q);
});

attachSuggestions($("#search-input"), searchOnPhone);
attachSuggestions($("#top-search-input"), searchFromTopBar);
$("#go-home").addEventListener("click", () => state.overlays.length && history.go(-state.overlays.length));

$("#mini").addEventListener("click", (e) => {
  if (!e.target.closest("button")) openOverlay("now");
});
$("#now-close").addEventListener("click", closeOverlay);
$("#art").addEventListener("click", togglePlay);

// Space bar = play/pause (when not typing)
document.addEventListener("keydown", (e) => {
  if (e.code === "Space" && e.target.tagName !== "INPUT") {
    e.preventDefault();
    togglePlay();
  }
});

// ---------- start ----------

// Installable app (Android APK via a Trusted Web Activity, "Add to Home Screen") + offline page
if ("serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js").catch(() => {});

applyTheme(store.get("theme", null));
renderHeader();
renderModes();
updatePlayButtons();
renderRecent();
renderMixes();
$("#home").classList.add("active");
if (!store.get("welcomed", false)) $("#welcome").classList.add("active");
$("#now").setAttribute("aria-hidden", String(!DESKTOP.matches));
loadHome();
