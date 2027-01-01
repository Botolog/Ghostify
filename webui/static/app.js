'use strict';

const $ = (selector, root = document) => root.querySelector(selector);
const $$ = (selector, root = document) => Array.from(root.querySelectorAll(selector));

const state = {
  view: 'library',
  playlists: [],
  currentPlaylist: null,
  lastPlaylistJson: '',
  queueSnapshot: null,
  settings: null,
  preview: null,
  searchResults: null,
  editingMetadataSongId: null,
  pollBusy: false,
  lyrics: {
    songId: null,
    text: null,
    source: null,
    edited: false,
    offsetMs: 0,
    lines: [],
    synced: false,
    loading: false,
    attempted: new Set(),
    asr: null,
    asrSongId: null,
    asrActiveSongId: null,
    rigidSyncing: false,
    nonrigidSyncing: false,
  },
  editor: {
    songId: null,
    lines: [],
    rawMode: false,
    rawText: '',
  },
  sleep: {
    endAt: null,
    totalMs: 0,
    timer: null,
  },
};

const player = {
  audio: document.getElementById('audio'),
  queue: [],
  order: [],
  pos: -1,
  shuffle: false,
  repeat: 'off',
  volume: 0.8,
  muted: false,
  current: null,
  seeking: false,
};

// ---------------------------------------------------------------------------
// Utilities
// ---------------------------------------------------------------------------

function esc(value) {
  return String(value == null ? '' : value)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function fmtTime(seconds) {
  if (!isFinite(seconds) || seconds < 0) seconds = 0;
  const total = Math.floor(seconds);
  const mins = Math.floor(total / 60);
  const secs = total % 60;
  if (mins >= 60) {
    const hours = Math.floor(mins / 60);
    const rem = mins % 60;
    return `${hours}:${String(rem).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
  }
  return `${mins}:${String(secs).padStart(2, '0')}`;
}

function fmtDurationMs(ms) {
  if (!ms) return '0:00';
  return fmtTime(Number(ms) / 1000);
}

function fmtLongDuration(ms) {
  if (!ms) return '0 min';
  const totalMinutes = Math.round(Number(ms) / 60000);
  if (totalMinutes < 60) return `${totalMinutes} min`;
  const hours = Math.floor(totalMinutes / 60);
  const mins = totalMinutes % 60;
  return mins ? `${hours} hr ${mins} min` : `${hours} hr`;
}

function fmtBytes(bytes) {
  const value = Number(bytes || 0);
  if (!value) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  const exp = Math.min(units.length - 1, Math.floor(Math.log(value) / Math.log(1024)));
  return `${(value / Math.pow(1024, exp)).toFixed(exp > 1 ? 1 : 0)} ${units[exp]}`;
}

function fmtDate(ms) {
  if (!ms) return 'never';
  try {
    return new Date(Number(ms)).toLocaleString();
  } catch (_) {
    return 'unknown';
  }
}

function fmtRelative(ms) {
  if (!ms) return 'never';
  const diff = Date.now() - Number(ms);
  if (diff < 60000) return 'just now';
  const mins = Math.round(diff / 60000);
  if (mins < 60) return `${mins}m ago`;
  const hours = Math.round(mins / 60);
  if (hours < 48) return `${hours}h ago`;
  const days = Math.round(hours / 24);
  return `${days}d ago`;
}

function coverMarkup(url, className, placeholder = '♪') {
  if (!url) return `<div class="${className} placeholder">${placeholder}</div>`;
  return `<img class="${className}" src="${esc(url)}" alt="" loading="lazy" referrerpolicy="no-referrer" onerror="this.style.visibility='hidden'">`;
}

function toast(message, type = 'info', timeout = 3200) {
  const container = $('#toasts');
  if (!container) return;
  const el = document.createElement('div');
  el.className = `toast ${type}`;
  el.textContent = message;
  container.appendChild(el);
  window.setTimeout(() => {
    el.style.opacity = '0';
    el.style.transform = 'translateY(6px)';
    el.style.transition = 'opacity .2s, transform .2s';
    window.setTimeout(() => el.remove(), 220);
  }, timeout);
}

async function api(path, options = {}) {
  const request = {
    method: options.method || 'GET',
    headers: {},
  };
  if (options.body !== undefined) {
    request.headers['Content-Type'] = 'application/json';
    request.body = JSON.stringify(options.body);
  }
  let response;
  try {
    response = await fetch(path, request);
  } catch (err) {
    const error = new Error('Cannot reach the Ghostify server. Is it still running?');
    error.cause = err;
    throw error;
  }
  const text = await response.text();
  let data = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch (_) {
      data = { error: text };
    }
  }
  if (!response.ok) {
    const message = (data && data.error) || `Request failed (${response.status})`;
    const error = new Error(message);
    error.status = response.status;
    error.code = data && data.code;
    error.data = data;
    throw error;
  }
  return data;
}

function showError(err) {
  console.error(err);
  toast(err && err.message ? err.message : String(err), 'error', 4500);
}

// ---------------------------------------------------------------------------
// Views / navigation
// ---------------------------------------------------------------------------

function showView(name) {
  const previous = state.view;
  state.view = name;
  for (const view of $$('.view')) {
    view.classList.toggle('hidden', view.id !== `view-${name}`);
  }
  for (const btn of $$('.nav-btn')) {
    btn.classList.toggle('active', btn.dataset.view === name || (name === 'playlist' && btn.dataset.view === 'library'));
  }
  const shell = $('.app-shell');
  if (shell) shell.classList.toggle('align-mode', name === 'align' || name === 'auto-align');
  if (previous === 'align' && name !== 'align') {
    leaveAlignView();
  }
  if (previous === 'auto-align' && name !== 'auto-align') {
    leaveAutoAlignView();
  }
  const main = $('#main');
  if (main) main.scrollTop = 0;
  if (name === 'library') loadLibrary();
  if (name === 'settings') loadSettings();
  if (name === 'align') enterAlignView();
  if (name === 'auto-align') enterAutoAlignView();
  if (name === 'search') {
    window.setTimeout(() => {
      const input = $('#search-input');
      if (input) input.focus();
    }, 20);
  }
}

// ---------------------------------------------------------------------------
// Library
// ---------------------------------------------------------------------------

async function loadLibrary(showLoading = true) {
  if (showLoading) {
    const loading = $('#library-loading');
    if (loading) loading.classList.remove('hidden');
  }
  try {
    const data = await api('/api/playlists');
    state.playlists = data.playlists || [];
    renderLibrary();
  } catch (err) {
    showError(err);
  } finally {
    const loading = $('#library-loading');
    if (loading) loading.classList.add('hidden');
  }
}

function renderLibrary() {
  const grid = $('#playlist-grid');
  const empty = $('#library-empty');
  const playlists = state.playlists || [];
  if (!playlists.length) {
    grid.innerHTML = '';
    empty.classList.remove('hidden');
    return;
  }
  empty.classList.add('hidden');
  grid.innerHTML = playlists
    .map((playlist) => {
      const total = Number(playlist.song_count || playlist.track_count || 0);
      const downloaded = Number(playlist.downloaded_count || 0);
      const pending = Number(playlist.pending_count || 0);
      const failed = Number(playlist.failed_count || 0);
      const originLabel = String(playlist.origin || 'SPOTIFY').toUpperCase();
      let badge = `<span class="pill">${downloaded}/${total}</span>`;
      if (pending > 0) badge = `<span class="pill accent">${pending} queued</span>`;
      else if (failed > 0) badge = `<span class="pill danger">${failed} failed</span>`;
      return `
        <div class="playlist-card" data-playlist-id="${esc(playlist.id)}">
          ${coverMarkup(playlist.cover_url, 'playlist-cover', '♪')}
          <div class="playlist-card-body">
            <div class="playlist-card-name">${esc(playlist.name || 'Untitled playlist')}</div>
            <div class="playlist-card-owner">${esc(originLabel)} · ${esc(playlist.owner || 'Public playlist')}</div>
            <div class="playlist-card-stats">
              <span>${badge}</span>
              <span class="playlist-card-actions">
                <button class="mini-icon-btn" data-card-action="sync" title="Re-sync playlist">⟳</button>
                <button class="mini-icon-btn danger" data-card-action="delete" title="Delete playlist">🗑</button>
              </span>
            </div>
          </div>
        </div>`;
    })
    .join('');
}

async function previewPlaylist(url) {
  const btn = $('#preview-btn');
  const panel = $('#preview-panel');
  if (!url) {
    toast('Paste a playlist URL first.', 'error');
    return;
  }
  btn.disabled = true;
  btn.textContent = 'Fetching…';
  panel.classList.add('hidden');
  panel.innerHTML = '';
  try {
    const data = await api('/api/playlists/preview', { method: 'POST', body: { url } });
    state.preview = { ...data, url };
    renderPreview();
  } catch (err) {
    showError(err);
  } finally {
    btn.disabled = false;
    btn.textContent = 'Preview';
  }
}

function renderPreview() {
  const panel = $('#preview-panel');
  const data = state.preview;
  if (!data) {
    panel.classList.add('hidden');
    panel.innerHTML = '';
    return;
  }
  const meta = data.metadata || {};
  const tracks = meta.tracks || [];
  const originLabel = data.origin === 'YOUTUBE' ? 'YouTube playlist' : 'Spotify playlist';
  const autoDownload = !!(state.settings && state.settings.auto_download_on_add);
  const trackPreview = tracks
    .slice(0, 3)
    .map((t) => esc(t.title || 'Untitled'))
    .join(' · ');
  panel.classList.remove('hidden');
  panel.innerHTML = `
    <div class="preview-inner">
      ${coverMarkup(meta.cover_url, 'preview-cover', '♪')}
      <div class="preview-info">
        <div class="preview-name">${esc(meta.name || 'Untitled playlist')}</div>
        <div class="preview-meta">${esc(originLabel)} · ${esc(meta.owner || 'Unknown owner')} · ${tracks.length} tracks${meta.description ? ' · ' + esc(String(meta.description).slice(0, 120)) : ''}</div>
        ${trackPreview ? `<div class="muted small" style="margin-bottom:8px">${trackPreview}${tracks.length > 3 ? ' …' : ''}</div>` : ''}
        <div class="preview-actions">
          ${data.duplicate
            ? `<span class="preview-warning">This playlist is already saved.</span>
               <button class="btn small" data-preview-action="open" data-playlist-id="${esc(data.existing_playlist_id || '')}">Open playlist</button>`
            : `<button class="btn primary" data-preview-action="save" data-auto="0">Save playlist</button>
               <button class="btn accent-outline" data-preview-action="save" data-auto="1">Save &amp; download${autoDownload ? ' (auto)' : ''}</button>`}
          <button class="btn ghost small" data-preview-action="cancel">Cancel</button>
        </div>
      </div>
    </div>`;
}

async function savePreviewPlaylist(autoDownload) {
  const data = state.preview;
  if (!data) return;
  const buttons = $$('[data-preview-action="save"]');
  for (const b of buttons) b.disabled = true;
  try {
    const saved = await api('/api/playlists', {
      method: 'POST',
      body: { url: data.url, auto_download: !!autoDownload },
    });
    state.preview = null;
    $('#preview-panel').classList.add('hidden');
    $('#preview-panel').innerHTML = '';
    $('#add-url-input').value = '';
    toast(`Saved “${saved.name}”${autoDownload ? ' and queued downloads' : ''}.`, 'success');
    await loadLibrary();
    if (autoDownload) startPollingSoon();
    await openPlaylist(saved.id);
  } catch (err) {
    if (err.code === 'DUPLICATE' && err.data && err.data.existing_playlist_id) {
      toast('This playlist is already saved.', 'error');
      state.preview.duplicate = true;
      state.preview.existing_playlist_id = err.data.existing_playlist_id;
      renderPreview();
    } else {
      showError(err);
    }
    for (const b of buttons) b.disabled = false;
  }
}

// ---------------------------------------------------------------------------
// Playlist detail
// ---------------------------------------------------------------------------

async function openPlaylist(playlistId) {
  state.currentPlaylist = null;
  state.lastPlaylistJson = '';
  showView('playlist');
  $('#playlist-header').innerHTML = '<div class="muted">Loading playlist…</div>';
  $('#playlist-toolbar').innerHTML = '';
  $('#playlist-notice').classList.add('hidden');
  $('#track-list').innerHTML = '';
  try {
    await loadPlaylistDetail(playlistId, { force: true });
  } catch (err) {
    showError(err);
    showView('library');
  }
}

function applyPlaylistDetail(playlist) {
  state.currentPlaylist = playlist;
  state.lastPlaylistJson = JSON.stringify(playlist);
  renderPlaylistHeader(playlist);
  renderPlaylistToolbar(playlist);
  renderTrackList(playlist);
}

async function loadPlaylistDetail(playlistId, options = {}) {
  const silent = !!options.silent && !options.force;
  if (!silent) {
    $('#track-list').innerHTML = '<div class="empty-state">Loading tracks…</div>';
  }
  const playlist = await api(`/api/playlists/${encodeURIComponent(playlistId)}`);
  if (options.silent) {
    const serialized = JSON.stringify(playlist);
    if (serialized === state.lastPlaylistJson) return;
  }
  if (state.currentPlaylist && state.currentPlaylist.id !== playlistId && silent) return;
  applyPlaylistDetail(playlist);
  updatePlayingHighlight();
}

function renderPlaylistHeader(playlist) {
  const container = $('#playlist-header');
  const origin = String(playlist.origin || 'SPOTIFY').toUpperCase();
  const originLabel = origin === 'YOUTUBE' ? 'YouTube Playlist' : 'Spotify Playlist';
  const total = Number(playlist.song_count || playlist.track_count || 0);
  const downloaded = Number(playlist.downloaded_count || 0);
  const failed = Number(playlist.failed_count || 0);
  const metaParts = [
    playlist.owner ? `By ${esc(playlist.owner)}` : 'Public playlist',
    `${downloaded}/${total} downloaded`,
    fmtLongDuration(playlist.total_duration_ms || 0),
  ];
  if (playlist.total_file_size_bytes) metaParts.push(fmtBytes(playlist.total_file_size_bytes));
  if (failed > 0) metaParts.push(`${failed} failed`);
  metaParts.push(`Synced ${esc(fmtRelative(playlist.last_synced_at))}`);
  container.innerHTML = `
    ${coverMarkup(playlist.cover_url, 'playlist-header-cover', '♪')}
    <div class="playlist-header-info">
      <div class="playlist-origin-label">${esc(originLabel)}</div>
      <div class="playlist-header-name">${esc(playlist.name || 'Untitled playlist')}</div>
      <div class="playlist-header-meta">${metaParts.join(' · ')}</div>
      ${playlist.description ? `<div class="playlist-header-desc">${esc(playlist.description)}</div>` : ''}
    </div>`;
}

function renderPlaylistToolbar(playlist) {
  const container = $('#playlist-toolbar');
  const total = Number(playlist.song_count || playlist.track_count || 0);
  const downloaded = Number(playlist.downloaded_count || 0);
  const missing = Math.max(0, total - downloaded);
  container.innerHTML = `
    <span class="toolbar-stats">${total} tracks · ${downloaded} downloaded</span>
    <button class="btn primary small" data-playlist-action="play-all">▶ Play all</button>
    <button class="btn accent-outline small" data-playlist-action="download-all">⬇ Download all${missing ? ` (${missing})` : ''}</button>
    <button class="btn small" data-playlist-action="sync">⟳ Re-sync</button>
    <div class="spacer"></div>
    <select id="playlist-sort" title="Sort playlist">
      <option value="">Playlist order</option>
      <option value="title:asc">Title A–Z</option>
      <option value="title:desc">Title Z–A</option>
      <option value="artists:asc">Artist A–Z</option>
      <option value="album:asc">Album A–Z</option>
      <option value="duration:asc">Duration short–long</option>
      <option value="duration:desc">Duration long–short</option>
      <option value="added:asc">Date added oldest</option>
      <option value="added:desc">Date added newest</option>
    </select>
    <button class="btn ghost small" data-playlist-action="rename">✎ Rename</button>
    <button class="btn danger small" data-playlist-action="delete">🗑 Delete</button>`;
}

function statusMarkup(song) {
  if (song.progress) {
    const percent = Math.max(0, Math.min(100, Number(song.progress.percent || 0)));
    const message = song.progress.state === 'queued' ? 'Queued' : `${percent}% ${song.progress.message || ''}`;
    return `
      <div class="track-progress-wrap">
        <span class="track-progress-text" title="${esc(message)}">${esc(message)}</span>
        <div class="progress-track"><div class="progress-fill" style="width:${percent}%"></div></div>
      </div>`;
  }
  if (song.downloaded) return '<span class="status-badge downloaded">Downloaded</span>';
  if (song.status === 'FAILED') {
    return `<span class="status-badge failed" data-track-action="download" title="${esc(song.error || 'Download failed — click to retry')}">Failed ↻</span>`;
  }
  if (song.status === 'QUEUED') return '<span class="status-badge queued">Queued</span>';
  if (song.status === 'DOWNLOADING') return '<span class="status-badge downloading">Downloading</span>';
  return '<span class="status-badge">Not downloaded</span>';
}

function renderTrackList(playlist) {
  const container = $('#track-list');
  const hideFailed = !!(state.settings && state.settings.hide_failed_songs);
  const songs = (playlist.songs || []).filter((song) => !(hideFailed && song.status === 'FAILED' && !song.downloaded));
  if (!songs.length) {
    container.innerHTML = '<div class="empty-state"><div class="empty-icon">♫</div><h3>No tracks to show</h3><p class="muted">Try re-syncing the playlist or turning off “Hide failed tracks”.</p></div>';
    return;
  }
  const playlistSongs = playlist.songs || [];
  container.innerHTML = songs
    .map((song) => {
      const fullIndex = playlistSongs.findIndex((s) => s.id === song.id);
      const subParts = [song.artists || 'Unknown artist'];
      if (song.album) subParts.push(song.album);
      if (song.has_lyrics) subParts.push('♪ lyrics');
      const isPlaying = player.current && player.current.id === song.id;
      const showDownload = !song.downloaded;
      return `
        <div class="track-row${isPlaying ? ' playing' : ''}" data-song-id="${esc(song.id)}" data-index="${fullIndex + 1}">
          <div class="track-index">${isPlaying ? '♪' : fullIndex + 1}</div>
          ${coverMarkup(song.cover_url, 'track-cover', '♪')}
          <div class="track-main">
            <div class="track-title" title="${esc(song.title || 'Untitled')}">${esc(song.title || 'Untitled')}</div>
            <div class="track-sub" title="${esc(subParts.join(' · '))}">${esc(subParts.join(' · '))}</div>
          </div>
          <div class="track-status">${statusMarkup(song)}</div>
          <div class="track-actions">
            ${showDownload ? `<button class="mini-icon-btn" data-track-action="download" title="${song.status === 'FAILED' ? 'Retry download' : 'Download track'}">⬇</button>` : ''}
            <button class="mini-icon-btn" data-track-action="queue" title="Add to playback queue" ${song.downloaded ? '' : 'disabled'}>＋</button>
            <button class="mini-icon-btn" data-track-action="lyrics" title="Play and show lyrics">♪</button>
            <button class="mini-icon-btn" data-track-action="edit" title="Edit metadata">✎</button>
            <button class="mini-icon-btn" data-track-action="up" title="Move up" ${fullIndex <= 0 ? 'disabled' : ''}>↑</button>
            <button class="mini-icon-btn" data-track-action="down" title="Move down" ${fullIndex >= playlistSongs.length - 1 ? 'disabled' : ''}>↓</button>
            <button class="mini-icon-btn danger" data-track-action="delete" title="Remove from playlist">✕</button>
          </div>
        </div>`;
    })
    .join('');
}

function playFromPlaylist(songId, options = {}) {
  const playlist = state.currentPlaylist;
  if (!playlist) return;
  const downloaded = (playlist.songs || []).filter((s) => s.downloaded);
  if (!downloaded.length) {
    toast('No downloaded tracks in this playlist yet. Use “Download all” first.', 'error');
    return;
  }
  let startIndex = downloaded.findIndex((s) => s.id === songId);
  if (startIndex < 0) {
    toast('Download this track before playing it.', 'error');
    return;
  }
  startPlaybackQueue(downloaded, startIndex, { openLyrics: options.openLyrics || false });
}

async function downloadAllPlaylist() {
  const playlist = state.currentPlaylist;
  if (!playlist) return;
  try {
    const data = await api(`/api/playlists/${encodeURIComponent(playlist.id)}/download`, {
      method: 'POST',
      body: {},
    });
    toast(`Queued ${data.queued || 0} track(s) for download.`, 'success');
    if (data.playlist) applyPlaylistDetail(data.playlist);
    startPollingSoon();
  } catch (err) {
    showError(err);
  }
}

async function syncPlaylist(playlistId) {
  try {
    const summary = await api(`/api/playlists/${encodeURIComponent(playlistId)}/sync`, {
      method: 'POST',
      body: {},
    });
    const bits = [];
    if (summary.added) bits.push(`+${summary.added} added`);
    if (summary.removed) bits.push(`−${summary.removed} removed`);
    if (summary.requeued) bits.push(`${summary.requeued} re-queued`);
    if (!bits.length) bits.push('up to date');
    toast(`Re-synced playlist: ${bits.join(', ')}.`, 'success');
    if (state.currentPlaylist && state.currentPlaylist.id === playlistId && summary.playlist) {
      applyPlaylistDetail(summary.playlist);
    }
    if (state.view === 'library') await loadLibrary(false);
    if (summary.queued) startPollingSoon();
  } catch (err) {
    showError(err);
  }
}

async function renameCurrentPlaylist() {
  const playlist = state.currentPlaylist;
  if (!playlist) return;
  const next = window.prompt('Rename playlist', playlist.name || '');
  if (next === null) return;
  const clean = next.trim();
  if (!clean) {
    toast('Playlist name cannot be empty.', 'error');
    return;
  }
  try {
    const updated = await api(`/api/playlists/${encodeURIComponent(playlist.id)}`, {
      method: 'PATCH',
      body: { name: clean },
    });
    applyPlaylistDetail(updated);
    toast('Playlist renamed.', 'success');
  } catch (err) {
    showError(err);
  }
}

async function deletePlaylistById(playlistId) {
  const playlist =
    state.playlists.find((p) => p.id === playlistId) ||
    (state.currentPlaylist && state.currentPlaylist.id === playlistId ? state.currentPlaylist : null);
  const name = playlist ? playlist.name : 'this playlist';
  if (!window.confirm(`Delete “${name}” and its downloaded files?`)) return;
  const wasCurrent = !!(state.currentPlaylist && state.currentPlaylist.id === playlistId);
  const deletedSongIds = new Set(wasCurrent ? (state.currentPlaylist.songs || []).map((s) => s.id) : []);
  try {
    await api(`/api/playlists/${encodeURIComponent(playlistId)}`, { method: 'DELETE' });
    toast('Playlist deleted.', 'success');
    if (wasCurrent) {
      state.currentPlaylist = null;
      showView('library');
    }
    if (player.current && (deletedSongIds.has(player.current.id) || player.current.playlist_id === playlistId)) {
      stopPlayback();
    }
    await loadLibrary(false);
  } catch (err) {
    showError(err);
  }
}

async function deleteSongById(songId) {
  if (!window.confirm('Remove this track from the playlist and delete its file?')) return;
  try {
    await api(`/api/songs/${encodeURIComponent(songId)}`, { method: 'DELETE' });
    toast('Track removed.', 'success');
    if (player.current && player.current.id === songId) {
      stopPlayback();
    }
    if (state.currentPlaylist) await loadPlaylistDetail(state.currentPlaylist.id, { force: true });
  } catch (err) {
    showError(err);
  }
}

async function downloadSongById(songId) {
  try {
    await api(`/api/songs/${encodeURIComponent(songId)}/download`, { method: 'POST', body: {} });
    toast('Track queued for download.', 'success');
    if (state.currentPlaylist) await loadPlaylistDetail(state.currentPlaylist.id, { force: true });
    startPollingSoon();
  } catch (err) {
    showError(err);
  }
}

async function moveSongById(songId, direction) {
  const playlist = state.currentPlaylist;
  if (!playlist) return;
  const songs = playlist.songs || [];
  const index = songs.findIndex((s) => s.id === songId);
  if (index < 0) return;
  const target = index + (direction === 'up' ? -1 : 1);
  if (target < 0 || target >= songs.length) return;
  try {
    await api(`/api/songs/${encodeURIComponent(songId)}/move`, {
      method: 'POST',
      body: { to_index: target },
    });
    await loadPlaylistDetail(playlist.id, { force: true });
  } catch (err) {
    showError(err);
  }
}

async function sortCurrentPlaylist(value) {
  const playlist = state.currentPlaylist;
  if (!playlist || !value) return;
  const [field, direction] = value.split(':');
  try {
    const updated = await api(`/api/playlists/${encodeURIComponent(playlist.id)}/sort`, {
      method: 'POST',
      body: { field, direction },
    });
    applyPlaylistDetail(updated);
    toast('Playlist sorted.', 'success');
  } catch (err) {
    showError(err);
  }
}

// ---------------------------------------------------------------------------
// Metadata edit modal
// ---------------------------------------------------------------------------

async function openMetadataModal(songId) {
  try {
    let song = (state.currentPlaylist && (state.currentPlaylist.songs || []).find((s) => s.id === songId)) || null;
    if (!song || song.lyrics === undefined) {
      song = await api(`/api/songs/${encodeURIComponent(songId)}`);
    }
    state.editingMetadataSongId = songId;
    $('#meta-title').value = song.title || '';
    $('#meta-artists').value = song.artists || '';
    $('#meta-album').value = song.album || '';
    $('#metadata-modal').classList.remove('hidden');
    window.setTimeout(() => $('#meta-title').focus(), 20);
  } catch (err) {
    showError(err);
  }
}

async function saveMetadataModal(event) {
  event.preventDefault();
  const songId = state.editingMetadataSongId;
  if (!songId) return;
  const title = $('#meta-title').value.trim();
  const artists = $('#meta-artists').value.trim();
  const album = $('#meta-album').value.trim();
  if (!title || !artists) {
    toast('Title and artists are required.', 'error');
    return;
  }
  try {
    const updated = await api(`/api/songs/${encodeURIComponent(songId)}`, {
      method: 'PATCH',
      body: { title, artists, album },
    });
    closeModal('metadata-modal');
    state.editingMetadataSongId = null;
    toast('Track metadata saved.', 'success');
    refreshPlayerSongMetadata(updated);
    if (state.currentPlaylist) await loadPlaylistDetail(state.currentPlaylist.id, { force: true });
  } catch (err) {
    showError(err);
  }
}

// ---------------------------------------------------------------------------
// Playback engine / queue
// ---------------------------------------------------------------------------

function startPlaybackQueue(songs, startIndex = 0, options = {}) {
  if (!songs || !songs.length) return;
  player.queue = songs.map((song) => ({ ...song }));
  const indices = player.queue.map((_, idx) => idx);
  const start = Math.max(0, Math.min(player.queue.length - 1, startIndex));
  if (player.shuffle) {
    const rest = indices.filter((idx) => idx !== start);
    for (let i = rest.length - 1; i > 0; i -= 1) {
      const j = Math.floor(Math.random() * (i + 1));
      [rest[i], rest[j]] = [rest[j], rest[i]];
    }
    player.order = [start, ...rest];
    player.pos = 0;
  } else {
    player.order = indices;
    player.pos = start;
  }
  loadCurrent(true);
  if (options.openLyrics) {
    openFullPlayer();
  }
  renderPlaybackQueue();
}

function loadCurrent(autoplay = false) {
  if (!player.queue.length || player.pos < 0 || player.pos >= player.order.length) {
    stopPlayback();
    return;
  }
  const queueIndex = player.order[player.pos];
  const song = player.queue[queueIndex];
  if (!song) {
    stopPlayback();
    return;
  }
  player.current = song;
  const audio = player.audio;
  audio.src = `/api/stream/${encodeURIComponent(song.id)}`;
  audio.load();
  audio.volume = player.volume;
  audio.muted = player.muted;
  updatePlayerDisplays();
  updatePlayingHighlight();
  renderPlaybackQueue();
  onTrackChanged(song);
  if (autoplay) {
    audio.play().catch((err) => {
      if (err && err.name !== 'AbortError') {
        toast('Could not start playback: ' + (err.message || 'browser blocked it'), 'error');
      }
    });
  }
  updatePlayIcons();
}

function togglePlay() {
  const audio = player.audio;
  if (!player.current) {
    if (state.currentPlaylist) {
      playAllPlaylist();
    }
    return;
  }
  if (audio.paused) {
    audio.play().catch((err) => toast('Playback failed: ' + (err.message || err), 'error'));
  } else {
    audio.pause();
  }
}

function replayCurrent() {
  const audio = player.audio;
  audio.currentTime = 0;
  audio.play().catch(() => {});
}

function playNext(manual = false) {
  const audio = player.audio;
  if (!player.queue.length) return;
  if (!manual && player.repeat === 'one') {
    replayCurrent();
    return;
  }
  if (player.pos + 1 < player.order.length) {
    player.pos += 1;
    loadCurrent(true);
    return;
  }
  const loopEnabled = player.repeat === 'all' || !!(state.settings && state.settings.loop_playlists);
  if (loopEnabled) {
    const indices = player.queue.map((_, idx) => idx);
    if (player.shuffle) {
      for (let i = indices.length - 1; i > 0; i -= 1) {
        const j = Math.floor(Math.random() * (i + 1));
        [indices[i], indices[j]] = [indices[j], indices[i]];
      }
      player.order = indices;
    } else {
      player.order = indices;
    }
    player.pos = 0;
    loadCurrent(true);
  } else if (!manual) {
    audio.pause();
    audio.currentTime = 0;
    updatePlayIcons();
  }
}

function playPrevious() {
  const audio = player.audio;
  if (!player.queue.length) return;
  if (audio.currentTime > 3 || player.pos <= 0) {
    audio.currentTime = 0;
    updateLyricsHighlight();
    return;
  }
  player.pos -= 1;
  loadCurrent(true);
}

function setShuffle(enabled) {
  if (player.shuffle === enabled) return;
  if (!player.queue.length || player.pos < 0) {
    player.shuffle = enabled;
    updatePlayerDisplays();
    return;
  }
  const currentIndex = player.order[player.pos];
  if (enabled) {
    const rest = player.queue.map((_, idx) => idx).filter((idx) => idx !== currentIndex);
    for (let i = rest.length - 1; i > 0; i -= 1) {
      const j = Math.floor(Math.random() * (i + 1));
      [rest[i], rest[j]] = [rest[j], rest[i]];
    }
    player.order = [currentIndex, ...rest];
    player.pos = 0;
  } else {
    player.order = player.queue.map((_, idx) => idx);
    player.pos = Math.max(0, player.order.indexOf(currentIndex));
  }
  player.shuffle = enabled;
  updatePlayerDisplays();
  renderPlaybackQueue();
  toast(enabled ? 'Shuffle on' : 'Shuffle off', 'info', 1400);
}

function cycleRepeat() {
  const order = ['off', 'all', 'one'];
  const idx = order.indexOf(player.repeat);
  player.repeat = order[(idx + 1) % order.length];
  updatePlayerDisplays();
  const labels = { off: 'Repeat off', all: 'Repeat all', one: 'Repeat one' };
  toast(labels[player.repeat], 'info', 1400);
}

function stopPlayback() {
  const audio = player.audio;
  audio.pause();
  audio.removeAttribute('src');
  audio.load();
  player.queue = [];
  player.order = [];
  player.pos = -1;
  player.current = null;
  updatePlayerDisplays();
  updatePlayingHighlight();
  renderPlaybackQueue();
  onTrackChanged(null);
}

function jumpToOrderPosition(position) {
  if (position < 0 || position >= player.order.length) return;
  player.pos = position;
  loadCurrent(true);
}

function addSongToPlaybackQueue(songId) {
  let song = null;
  if (state.currentPlaylist) {
    song = (state.currentPlaylist.songs || []).find((s) => s.id === songId);
  }
  if (!song && state.searchResults) {
    const hit = (state.searchResults.songs || []).find((s) => s.song_id === songId);
    if (hit) {
      song = {
        id: hit.song_id,
        title: hit.title,
        artists: hit.artists,
        album: hit.album,
        duration_ms: hit.duration_ms,
        cover_url: hit.cover_url,
        downloaded: hit.downloaded,
        status: hit.status,
      };
    }
  }
  if (!song) {
    toast('Track not found.', 'error');
    return;
  }
  if (!song.downloaded) {
    toast('Download this track before adding it to the queue.', 'error');
    return;
  }
  if (!player.current || !player.queue.length) {
    startPlaybackQueue([song], 0, {});
    return;
  }
  if (player.queue.some((item) => item.id === song.id)) {
    toast('Track is already in the queue.', 'info');
    return;
  }
  const copy = { ...song };
  player.queue.push(copy);
  player.order.push(player.queue.length - 1);
  renderPlaybackQueue();
  toast(`Added “${song.title}” to the queue.`, 'success');
}

function refreshPlayerSongMetadata(song) {
  if (!song) return;
  const update = (item) => {
    if (item && item.id === song.id) {
      item.title = song.title;
      item.artists = song.artists;
      item.album = song.album;
    }
  };
  player.queue.forEach(update);
  update(player.current);
  updatePlayerDisplays();
  renderPlaybackQueue();
}

function updatePlayerDisplays() {
  const song = player.current;
  const cover = song ? song.cover_url : null;
  const title = song ? song.title || 'Untitled' : 'Nothing playing';
  const artist = song ? song.artists || 'Unknown artist' : 'Pick a downloaded track from a playlist';

  for (const [imgId, placeholderId] of [
    ['bar-cover', 'bar-cover-placeholder'],
    ['full-cover', 'full-cover-placeholder'],
  ]) {
    const img = document.getElementById(imgId);
    const placeholder = document.getElementById(placeholderId);
    if (!img || !placeholder) continue;
    if (cover) {
      img.src = cover;
      img.style.display = '';
      placeholder.style.display = 'none';
      img.onerror = () => {
        img.style.display = 'none';
        placeholder.style.display = 'grid';
      };
    } else {
      img.style.display = 'none';
      img.removeAttribute('src');
      placeholder.style.display = 'grid';
    }
  }
  $('#bar-title').textContent = title;
  $('#bar-artist').textContent = artist;
  $('#full-title').textContent = title;
  $('#full-artist').textContent = artist;
  document.title = song ? `${title} · Ghostify Web` : 'Ghostify Web';

  const shuffleButtons = [$('#bar-shuffle'), $('#full-shuffle')];
  for (const btn of shuffleButtons) {
    if (btn) btn.classList.toggle('active', player.shuffle);
  }
  const repeatButtons = [$('#bar-repeat'), $('#full-repeat')];
  for (const btn of repeatButtons) {
    if (!btn) continue;
    btn.textContent = player.repeat === 'one' ? '🔂' : '🔁';
    btn.classList.toggle('active', player.repeat !== 'off');
    btn.title = player.repeat === 'one' ? 'Repeat one' : player.repeat === 'all' ? 'Repeat all' : 'Repeat off';
  }
  $('#mute-btn').textContent = player.muted || player.volume === 0 ? '🔇' : '🔊';
  $$('.full-volume-row [data-player-action="mute"]').forEach((btn) => {
    btn.textContent = player.muted || player.volume === 0 ? '🔇' : '🔊';
  });
  updateSeekAndVolumeControls();
  if ('mediaSession' in navigator) {
    try {
      if (song) {
        navigator.mediaSession.metadata = new MediaMetadata({
          title: song.title || 'Untitled',
          artist: song.artists || '',
          album: song.album || '',
          artwork: song.cover_url ? [{ src: song.cover_url }] : [],
        });
      } else {
        navigator.mediaSession.metadata = null;
      }
    } catch (_) {}
  }
}

function updatePlayIcons() {
  const playing = !player.audio.paused;
  for (const el of $$('[data-bind="play-icon"]')) {
    el.textContent = playing ? '⏸' : '▶';
  }
}

function updateSeekAndVolumeControls() {
  const audio = player.audio;
  const duration = isFinite(audio.duration) && audio.duration > 0
    ? audio.duration
    : player.current && player.current.duration_ms
      ? Number(player.current.duration_ms) / 1000
      : 0;
  const current = isFinite(audio.currentTime) ? audio.currentTime : 0;
  if (!player.seeking) {
    for (const input of $$('.seek')) {
      input.value = duration > 0 ? String(Math.round((current / duration) * 1000)) : '0';
    }
    for (const id of ['#bar-current-time', '#full-current-time']) {
      const el = $(id);
      if (el) el.textContent = fmtTime(current);
    }
  }
  for (const id of ['#bar-duration', '#full-duration']) {
    const el = $(id);
    if (el) el.textContent = fmtTime(duration);
  }
  for (const id of ['#bar-volume', '#full-volume']) {
    const el = $(id);
    if (el && document.activeElement !== el) el.value = String(Math.round(player.volume * 100));
  }
}

function updatePlayingHighlight() {
  const playingId = player.current ? player.current.id : null;
  for (const row of $$('#track-list .track-row')) {
    const isPlaying = row.dataset.songId === playingId;
    row.classList.toggle('playing', isPlaying);
    const idx = row.querySelector('.track-index');
    if (idx) {
      idx.textContent = isPlaying ? '♪' : (row.dataset.index || idx.textContent);
    }
  }
}

function renderPlaybackQueue() {
  const container = $('#playback-queue-list');
  if (!container) return;
  if (!player.queue.length || player.pos < 0) {
    container.innerHTML = '<div class="queue-empty">Nothing queued. Play a playlist or click a downloaded track.</div>';
    return;
  }
  const currentId = player.current ? player.current.id : null;
  container.innerHTML = player.order
    .map((queueIndex, orderPos) => {
      const song = player.queue[queueIndex];
      if (!song) return '';
      const isCurrent = orderPos === player.pos;
      const sub = [song.artists || 'Unknown artist'];
      if (song.album) sub.push(song.album);
      return `
        <div class="queue-item${isCurrent ? ' playing' : ''}" data-order-pos="${orderPos}">
          ${coverMarkup(song.cover_url, 'queue-item-cover', '♪')}
          <div class="queue-item-main">
            <div class="queue-item-title">${esc(song.title || 'Untitled')}</div>
            <div class="queue-item-sub">${esc(sub.join(' · '))}</div>
          </div>
          <span class="muted small">${isCurrent ? '♪' : fmtDurationMs(song.duration_ms || 0)}</span>
        </div>`;
    })
    .join('');
}

function renderDownloadQueue() {
  const snapshot = state.queueSnapshot;
  const list = $('#download-queue-list');
  if (!list) return;
  if (!snapshot) {
    list.innerHTML = '<div class="queue-empty">Loading queue…</div>';
    return;
  }
  const tasks = (snapshot.tasks || []).slice().sort((a, b) => {
    const rank = { running: 0, queued: 1, failed: 2, done: 3, canceled: 4 };
    return (rank[a.state] !== undefined ? rank[a.state] : 9) - (rank[b.state] !== undefined ? rank[b.state] : 9);
  });
  if (!tasks.length) {
    list.innerHTML = '<div class="queue-empty">No download activity yet.</div>';
  } else {
    list.innerHTML = tasks
      .map((task) => {
        const percent = Math.max(0, Math.min(100, Number(task.percent || 0)));
        let subtitle = task.message || task.state;
        if (task.state === 'failed' && task.error) subtitle = task.error;
        if (task.state === 'done') subtitle = 'Downloaded';
        return `
          <div class="queue-item">
            <div class="queue-item-main" style="width:100%">
              <div class="queue-item-title">${esc(task.title || 'Track')}</div>
              <div class="queue-item-sub" title="${esc(subtitle)}">${esc(subtitle)}</div>
              ${task.state === 'running' || task.state === 'queued' ? `
                <div class="progress-track small-track"><div class="progress-fill" style="width:${task.state === 'queued' ? 0 : percent}%"></div></div>` : ''}
            </div>
            <span class="muted small">${task.state === 'running' ? `${percent}%` : esc(task.state)}</span>
          </div>`;
      })
      .join('');
  }
  const pauseBtn = $('#queue-pause-btn');
  const resumeBtn = $('#queue-resume-btn');
  if (pauseBtn) pauseBtn.disabled = !!snapshot.paused;
  if (resumeBtn) resumeBtn.disabled = !snapshot.paused;
  updateSidebarQueue(snapshot);
}

function updateSidebarQueue(snapshot) {
  if (!snapshot) return;
  const tasks = snapshot.tasks || [];
  const running = tasks.filter((t) => t.state === 'running');
  const queued = tasks.filter((t) => t.state === 'queued');
  const active = Number(snapshot.active_count || running.length) + Number(snapshot.pending_count || queued.length);
  const countEl = $('#sidebar-queue-count');
  const textEl = $('#sidebar-queue-text');
  const fillEl = $('#sidebar-queue-progress');
  if (countEl) countEl.textContent = String(active);
  if (!textEl) return;
  if (snapshot.paused && active > 0) {
    textEl.textContent = `Paused · ${active} remaining`;
  } else if (running.length) {
    const top = running[0];
    textEl.textContent = `${top.title || 'Track'} · ${top.percent || 0}%`;
  } else if (queued.length) {
    textEl.textContent = `${queued.length} queued`;
  } else {
    textEl.textContent = 'Idle';
  }
  if (fillEl) {
    const runningPct = running.length ? Number(running[0].percent || 0) : 0;
    fillEl.style.width = `${active ? Math.max(4, Math.min(100, runningPct)) : 0}%`;
  }
}

function openQueueDrawer(tab = 'playback') {
  $('#queue-drawer').classList.remove('hidden');
  switchQueueTab(tab);
  renderPlaybackQueue();
  renderDownloadQueue();
}

function closeQueueDrawer() {
  $('#queue-drawer').classList.add('hidden');
}

function switchQueueTab(tab) {
  for (const btn of $$('[data-queue-tab]')) {
    btn.classList.toggle('active', btn.dataset.queueTab === tab);
  }
  $('#queue-playback-tab').classList.toggle('hidden', tab !== 'playback');
  $('#queue-downloads-tab').classList.toggle('hidden', tab !== 'downloads');
}

function openFullPlayer() {
  $('#full-player').classList.remove('hidden');
  renderPlayerAsrBar();
  renderLyricsDisplay();
  updatePlayerDisplays();
  updateLyricsHighlight(true);
  if (player.current && player.current.id) loadAsrForSong(player.current.id);
  maybeAutoFetchLyrics('open');
}

function closeFullPlayer() {
  $('#full-player').classList.add('hidden');
}

// ---------------------------------------------------------------------------
// Sleep timer
// ---------------------------------------------------------------------------

function updateSleepStatus() {
  const status = $('#sleep-status');
  if (!state.sleep.endAt) {
    if (status) status.textContent = 'Playback will pause when the timer ends.';
    return;
  }
  const remaining = Math.max(0, state.sleep.endAt - Date.now());
  const mins = Math.floor(remaining / 60000);
  const secs = Math.floor((remaining % 60000) / 1000);
  if (status) status.textContent = `Pausing in ${mins}:${String(secs).padStart(2, '0')}`;
}

function cancelSleepTimer(silent = false) {
  if (state.sleep.timer) {
    window.clearInterval(state.sleep.timer);
    state.sleep.timer = null;
  }
  state.sleep.endAt = null;
  state.sleep.totalMs = 0;
  updateSleepStatus();
  const btn = $('#open-sleep-btn');
  if (btn) btn.classList.remove('active');
  if (!silent) toast('Sleep timer canceled.', 'info', 1600);
}

function startSleepTimer(minutes) {
  const value = Number(minutes);
  if (!isFinite(value) || value <= 0) {
    toast('Enter a valid number of minutes.', 'error');
    return;
  }
  cancelSleepTimer(true);
  const ms = Math.round(value * 60000);
  state.sleep.endAt = Date.now() + ms;
  state.sleep.totalMs = ms;
  updateSleepStatus();
  const btn = $('#open-sleep-btn');
  if (btn) btn.classList.add('active');
  const timer = window.setInterval(() => {
    if (!state.sleep.endAt) return;
    if (Date.now() >= state.sleep.endAt) {
      player.audio.pause();
      cancelSleepTimer(true);
      toast('Sleep timer ended — playback paused.', 'info', 3000);
      return;
    }
    updateSleepStatus();
  }, 500);
  state.sleep.timer = timer;
  updateSleepStatus();
  toast(`Sleep timer set for ${value} minute${value === 1 ? '' : 's'}.`, 'success', 1800);
}

// ---------------------------------------------------------------------------
// Lyrics: loading, synced display, offset, editing
// ---------------------------------------------------------------------------

function parseLrc(text) {
  const result = { synced: false, lines: [] };
  if (!text) return result;
  const tagRe = /\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]/g;
  for (const rawLine of String(text).split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line) continue;
    const matches = Array.from(line.matchAll(tagRe));
    if (!matches.length) continue;
    const last = matches[matches.length - 1];
    const content = line.slice(last.index + last[0].length).trim();
    if (!content) continue;
    for (const match of matches) {
      const mins = parseInt(match[1], 10);
      const secs = parseInt(match[2], 10);
      const frac = match[3] || '0';
      let ms = 0;
      if (frac.length === 1) ms = parseInt(frac, 10) * 100;
      else if (frac.length === 2) ms = parseInt(frac, 10) * 10;
      else ms = parseInt(frac.slice(0, 3), 10);
      result.lines.push({
        timeMs: mins * 60000 + secs * 1000 + ms,
        text: content,
      });
    }
  }
  result.lines.sort((a, b) => a.timeMs - b.timeMs);
  result.synced = result.lines.length > 0;
  return result;
}

function parseTimestampToMs(text) {
  const match = String(text || '').trim().match(/^(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?$/);
  if (!match) return null;
  const mins = parseInt(match[1], 10);
  const secs = parseInt(match[2], 10);
  const frac = match[3] || '0';
  let ms = 0;
  if (frac.length === 1) ms = parseInt(frac, 10) * 100;
  else if (frac.length === 2) ms = parseInt(frac, 10) * 10;
  else ms = parseInt(frac.slice(0, 3), 10);
  if (secs >= 60) return null;
  return mins * 60000 + secs * 1000 + ms;
}

function formatLrcTimestamp(ms) {
  const value = Math.max(0, Math.round(Number(ms) || 0));
  const mins = Math.floor(value / 60000);
  const secs = Math.floor((value % 60000) / 1000);
  const cs = Math.floor((value % 1000) / 10);
  return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}.${String(cs).padStart(2, '0')}`;
}

function toLrcString(lines) {
  return lines
    .filter((line) => String(line.text || '').trim().length > 0)
    .map((line) => `[${formatLrcTimestamp(line.timeMs)}] ${String(line.text).trim()}`)
    .join('\n');
}

function lyricSourceLabel(source) {
  if (!source) return 'lyrics';
  const key = String(source).toLowerCase();
  if (key === 'download') return 'fetched during download';
  if (key === 'asr') return 'AI generated (ASR)';
  if (key === 'lrclib') return 'LRCLIB (lrclib.net)';
  if (key === 'rigid-align' || key === 'rigid_align' || key === 'rigid') return 'Rigid aligned (best model)';
  if (key === 'nonrigid-align' || key === 'nonrigid_align' || key === 'nonrigid' || key === 'non-rigid') return 'Non-rigid aligned (A+B best models)';
  return source;
}

// ---------------------------------------------------------------------------
// Regular player: AI timing comparison (nano vs 2.0)
// ---------------------------------------------------------------------------

const PLAYER_ASR_VIEW_KEY = 'ghostify.player.asrView.v1';

function playerAsrModels(result) {
  if (!result) return [];
  const entries = asrResultModels(result);
  if (entries.length) return entries;
  if (Array.isArray(result.lines) && result.lines.length) {
    return [{
      key: 'nano',
      model_id: result.model_id || 'CohereLabs/cohere-transcribe-2.0-nano',
      label: 'Cohere 2.0 nano',
      words: result.words || [],
      lines: result.lines,
      lrc: result.lrc || '',
      stats: result.stats || {},
      warnings: result.warnings || [],
      mode: (result.stats || {}).mode || 'reference',
    }];
  }
  return [];
}

function getPlayerAsrViewPreference() {
  try {
    return window.localStorage.getItem(PLAYER_ASR_VIEW_KEY) || 'both';
  } catch (_) {
    return 'both';
  }
}

function setPlayerAsrViewPreference(view) {
  try {
    window.localStorage.setItem(PLAYER_ASR_VIEW_KEY, view);
  } catch (_) {}
}

function resolvePlayerAsrView(models) {
  if (!models || !models.length) return 'lyrics';
  const stored = getPlayerAsrViewPreference();
  if (stored === 'both') return models.length >= 2 ? 'both' : models[0].key;
  if (stored === 'lyrics') return 'lyrics';
  if (models.some((model) => model.key === stored)) return stored;
  return models.length >= 2 ? 'both' : models[0].key;
}

function playerModelTranscribeTime(result, key, model) {
  const top = result && result.timings && result.timings.models
    ? result.timings.models[key]
    : null;
  const timing = (top && Number(top.transcribe_s)) || Number(model && model.timings && model.timings.transcribe_s) || 0;
  return timing > 0 ? timing : 0;
}

function playerModelSubtitle(result, model) {
  const bits = [];
  const transcribeS = playerModelTranscribeTime(result, model.key, model);
  if (transcribeS > 0) bits.push(`transcribe ${transcribeS.toFixed(2)} s`);
  const comparison = result && result.timings && result.timings.comparison;
  if (comparison && model.key === comparison.model && comparison.transcribe_ratio != null) {
    bits.push(`${Number(comparison.transcribe_ratio).toFixed(2)}× slower than nano`);
  } else if (comparison && model.key === comparison.baseline) {
    bits.push('baseline');
  }
  const lines = model.lines || [];
  const estimated = lines.filter((line) => line.estimated).length;
  bits.push(`${lines.length} lines`);
  if (estimated) bits.push(`${estimated} estimated`);
  return bits.join(' · ');
}

function playerAsrLineHtml(line, idx, key) {
  const ts = formatLrcTimestamp(line.time_ms);
  const est = line.estimated
    ? '<span class="player-asr-est" title="Estimated timing (no ASR match for this line)">est</span>'
    : '';
  return `<div class="lrc-line player-asr-line${line.estimated ? ' estimated' : ''}" data-player-line-model="${esc(key)}" data-line-index="${idx}" data-time-ms="${Number(line.time_ms) || 0}">
    <span class="player-asr-ts">${ts}</span>
    <span class="player-asr-text">${esc(line.text)}</span>
    ${est}
  </div>`;
}

function renderPlayerAsrDisplay(container, models, view) {
  const result = state.lyrics.asr;
  if (view === 'both' && models.length >= 2) {
    container.classList.add('asr-compare-active');
    container.innerHTML = `<div class="player-asr-compare">${models.map((model) => `
      <div class="player-asr-column" data-player-asr-column="${esc(model.key)}">
        <div class="player-asr-col-head">
          <div class="player-asr-col-title">
            <strong>${esc(asrModelDisplayName(model))}</strong>
            <span class="asr-badge gpu">${esc(model.key)}</span>
          </div>
          <div class="player-asr-col-sub muted small">${esc(playerModelSubtitle(result, model))}</div>
        </div>
        <div class="player-asr-lines" data-player-asr-lines="${esc(model.key)}">
          ${(model.lines || []).map((line, idx) => playerAsrLineHtml(line, idx, model.key)).join('')
            || '<div class="lyrics-empty muted">No lines generated.</div>'}
        </div>
      </div>`).join('')}</div>`;
    updateLyricsHighlight(true);
    return;
  }
  const model = models.find((entry) => entry.key === view) || models[0];
  if (!model) return;
  container.classList.remove('asr-compare-active');
  container.innerHTML = `<div class="player-asr-single">
    <div class="player-asr-single-head">
      <div class="player-asr-col-title">
        <strong>${esc(asrModelDisplayName(model))}</strong>
        <span class="asr-badge gpu">${esc(model.key)}</span>
      </div>
      <div class="player-asr-col-sub muted small">${esc(playerModelSubtitle(result, model))}</div>
    </div>
    <div class="player-asr-lines player-asr-lines-single" data-player-asr-lines="${esc(model.key)}">
      ${(model.lines || []).map((line, idx) => playerAsrLineHtml(line, idx, model.key)).join('')
        || '<div class="lyrics-empty muted">No lines generated.</div>'}
    </div>
  </div>`;
  updateLyricsHighlight(true);
}

function renderPlayerAsrBar() {
  const bar = $('#player-asr-bar');
  if (!bar) return;
  const models = playerAsrModels(state.lyrics.asr);
  if (!models.length) {
    bar.classList.add('hidden');
    return;
  }
  bar.classList.remove('hidden');
  const result = state.lyrics.asr;
  const view = resolvePlayerAsrView(models);
  const speedEl = $('#player-asr-speed');
  if (speedEl) {
    const comparison = result && result.timings && result.timings.comparison;
    if (comparison && comparison.transcribe_ratio != null) {
      const ratio = Number(comparison.transcribe_ratio);
      const nanoT = Number(comparison.transcribe_nano_s) || 0;
      const fullT = Number(comparison.transcribe_full_s) || 0;
      speedEl.textContent = `Cohere 2.0 is ${ratio.toFixed(2)}× slower than nano (${fullT.toFixed(2)} s vs ${nanoT.toFixed(2)} s transcription)`;
    } else if (models.length > 1) {
      speedEl.textContent = 'Cohere 2.0 nano vs Cohere 2.0 — pick a model or compare side by side';
    } else {
      speedEl.textContent = asrModelDisplayName(models[0]);
    }
  }
  for (const btn of $$('.player-asr-mode', bar)) {
    const wanted = btn.dataset.playerAsrView;
    let available = wanted === 'lyrics';
    if (wanted === 'both') available = models.length >= 2;
    else if (wanted !== 'lyrics') available = models.some((model) => model.key === wanted);
    btn.classList.toggle('hidden', !available);
    btn.classList.toggle('active', available && wanted === view);
    if (available && wanted !== 'lyrics' && wanted !== 'both') {
      const model = models.find((entry) => entry.key === wanted);
      const transcribeS = playerModelTranscribeTime(result, wanted, model);
      btn.textContent = wanted === 'full' ? '2.0' : (wanted === 'nano' ? 'Nano' : asrModelDisplayName(model));
      btn.title = model
        ? `${asrModelDisplayName(model)}${transcribeS > 0 ? ` · ${transcribeS.toFixed(2)} s transcribe` : ''}`
        : '';
    }
  }
}

function setPlayerAsrResult(songId, result) {
  if (!songId || state.lyrics.songId !== songId) return;
  state.lyrics.asrSongId = songId;
  state.lyrics.asr = result || null;
  renderPlayerAsrBar();
  updateLyricsHeader();
  renderLyricsDisplay();
  updateLyricsHighlight(true);
}

async function loadAsrForSong(songId) {
  if (!songId) return;
  try {
    const data = await api(`/api/songs/${encodeURIComponent(songId)}/generation`);
    if (state.lyrics.songId !== songId) return;
    state.lyrics.asrSongId = songId;
    state.lyrics.asr = (data && data.result) || null;
    renderPlayerAsrBar();
    updateLyricsHeader();
    renderLyricsDisplay();
    updateLyricsHighlight(true);
  } catch (err) {
    if (state.lyrics.songId === songId) {
      state.lyrics.asr = null;
      state.lyrics.asrSongId = songId;
      renderPlayerAsrBar();
      updateLyricsHeader();
      renderLyricsDisplay();
    }
  }
}

function seekPlayerAsrMs(ms) {
  const target = Math.max(0, (Number(ms) + Number(state.lyrics.offsetMs || 0)) / 1000);
  player.audio.currentTime = target;
  updateLyricsHighlight(true);
  updateSeekAndVolumeControls();
}

function onTrackChanged(song) {
  // Reset lyrics state and load stored lyrics for the new song.
  state.lyrics.songId = song ? song.id : null;
  state.lyrics.text = null;
  state.lyrics.source = null;
  state.lyrics.edited = false;
  state.lyrics.offsetMs = 0;
  state.lyrics.lines = [];
  state.lyrics.synced = false;
  state.lyrics.activeIndex = -1;
  state.lyrics.loading = !!song;
  state.lyrics.asr = null;
  state.lyrics.asrSongId = null;
  renderPlayerAsrBar();
  updateLyricsHeader();
  if (!song) {
    renderLyricsDisplay();
    return;
  }
  renderLyricsDisplay();
  loadAsrForSong(song.id);
  loadLyricsForSong(song.id).then(() => {
    if (state.lyrics.songId !== song.id) return;
    if (!state.lyrics.text) {
      if (!$('#full-player').classList.contains('hidden')) {
        maybeAutoFetchLyrics('open');
      } else if (state.settings && state.settings.auto_fetch_lyrics) {
        maybeAutoFetchLyrics('track');
      }
    }
  });
}

async function loadLyricsForSong(songId) {
  state.lyrics.loading = true;
  updateLyricsHeader();
  renderLyricsDisplay();
  try {
    const data = await api(`/api/songs/${encodeURIComponent(songId)}/lyrics`);
    if (state.lyrics.songId !== songId) return;
    applyLyricsPayload(data);
  } catch (err) {
    if (state.lyrics.songId === songId) {
      state.lyrics.loading = false;
      updateLyricsHeader();
      renderLyricsDisplay();
      console.warn('Could not load lyrics', err);
    }
  }
}

function applyLyricsPayload(data) {
  state.lyrics.text = data.lyrics || null;
  state.lyrics.source = data.lyrics_source || null;
  state.lyrics.edited = !!data.lyrics_edited;
  state.lyrics.offsetMs = Number(data.lyrics_offset_ms || 0);
  const parsed = parseLrc(state.lyrics.text || '');
  state.lyrics.synced = parsed.synced;
  state.lyrics.lines = parsed.lines;
  state.lyrics.activeIndex = -1;
  state.lyrics.loading = false;
  updateLyricsHeader();
  renderLyricsDisplay();
}

function updateLyricsHeader() {
  const sourceEl = $('#lyrics-source');
  const asrModels = playerAsrModels(state.lyrics.asr);
  const asrView = resolvePlayerAsrView(asrModels);
  const asrActive = asrModels.length > 0 && asrView !== 'lyrics';
  if (sourceEl) {
    if (asrActive) {
      if (asrView === 'both') {
        sourceEl.textContent = `AI timing · ${asrModels.map((m) => asrModelDisplayName(m)).join(' + ')} · side by side`;
      } else {
        const model = asrModels.find((m) => m.key === asrView) || asrModels[0];
        const transcribeS = playerModelTranscribeTime(state.lyrics.asr, model.key, model);
        sourceEl.textContent = `AI timing · ${asrModelDisplayName(model)}${transcribeS > 0 ? ` · ${transcribeS.toFixed(2)} s transcribe` : ''}`;
      }
    } else if (state.lyrics.loading) {
      sourceEl.textContent = 'Loading lyrics…';
    } else if (!state.lyrics.text) {
      sourceEl.textContent = 'No lyrics loaded';
    } else {
      const editedLabel = state.lyrics.edited ? 'edited · ' : '';
      sourceEl.textContent = `${editedLabel}${lyricSourceLabel(state.lyrics.source)} · ${state.lyrics.synced ? 'synced' : 'plain text'}`;
    }
  }
  const offsetEl = $('#lyrics-offset-value');
  if (offsetEl) {
    const value = Number(state.lyrics.offsetMs || 0);
    offsetEl.textContent = `${value > 0 ? '+' : ''}${value} ms`;
  }
  const hasLyricsOrAsr = !!state.lyrics.text || asrModels.length > 0;
  for (const id of ['#offset-minus-500', '#offset-minus-100', '#offset-plus-100', '#offset-plus-500', '#offset-reset']) {
    const btn = $(id);
    if (btn) btn.disabled = !state.lyrics.songId || !hasLyricsOrAsr;
  }
  const syncBusy = !!(state.lyrics.rigidSyncing || state.lyrics.nonrigidSyncing);
  const rigidBtn = $('#player-rigid-sync-btn');
  if (rigidBtn) {
    rigidBtn.disabled = !state.lyrics.songId || state.lyrics.loading || syncBusy;
    rigidBtn.textContent = state.lyrics.rigidSyncing ? 'Syncing…' : '⚡ Rigid Sync';
  }
  const nonrigidBtn = $('#player-nonrigid-sync-btn');
  if (nonrigidBtn) {
    nonrigidBtn.disabled = !state.lyrics.songId || state.lyrics.loading || syncBusy;
    nonrigidBtn.textContent = state.lyrics.nonrigidSyncing ? 'Syncing…' : '⚡ Non-rigid Sync';
  }
}

function renderLyricsDisplay() {
  const container = $('#lyrics-display');
  if (!container) return;
  const asrModels = playerAsrModels(state.lyrics.asr);
  const asrView = resolvePlayerAsrView(asrModels);
  if (asrModels.length && asrView !== 'lyrics') {
    renderPlayerAsrDisplay(container, asrModels, asrView);
    return;
  }
  container.classList.remove('asr-compare-active');
  if (state.lyrics.loading) {
    container.innerHTML = '<div class="lyrics-empty muted">Loading lyrics…</div>';
    return;
  }
  const text = state.lyrics.text;
  if (!text) {
    const song = player.current;
    const hint = song
      ? `No lyrics saved for “${esc(song.title || 'this track')}” yet. Click Fetch LRCLIB, or paste them with Edit / Sync.`
      : 'Play a track and fetch lyrics from LRCLIB to see them here.';
    container.innerHTML = `<div class="lyrics-empty muted">${hint}</div>`;
    return;
  }
  if (state.lyrics.synced && state.lyrics.lines.length) {
    container.innerHTML = state.lyrics.lines
      .map((line, idx) => `<div class="lrc-line" data-line-index="${idx}">${esc(line.text)}</div>`)
      .join('');
    state.lyrics.activeIndex = -1;
    updateLyricsHighlight(true);
  } else {
    container.innerHTML = `<div class="lyrics-plain">${esc(text)}</div>`;
  }
}

function updateLyricsHighlight(forceScroll = false) {
  const container = $('#lyrics-display');
  if (!container) return;
  const asrModels = playerAsrModels(state.lyrics.asr);
  const asrView = resolvePlayerAsrView(asrModels);
  if (asrModels.length && asrView !== 'lyrics') {
    const columns = $$('.player-asr-lines[data-player-asr-lines]', container);
    if (!columns.length) return;
    const currentMs = (player.audio.currentTime || 0) * 1000;
    const offset = Number(state.lyrics.offsetMs || 0);
    for (const col of columns) {
      const lineEls = $$('.lrc-line', col);
      let active = -1;
      for (let i = 0; i < lineEls.length; i += 1) {
        const timeMs = Number(lineEls[i].dataset.timeMs) || 0;
        if (timeMs + offset <= currentMs + 40) active = i;
        else break;
      }
      if (col._asrActive === active && !forceScroll) continue;
      col._asrActive = active;
      lineEls.forEach((el, idx) => {
        el.classList.toggle('current', idx === active);
        el.classList.toggle('past', idx < active);
      });
      if (active >= 0 && !$('#full-player').classList.contains('hidden')) {
        const el = lineEls[active];
        const scroller = col.classList.contains('player-asr-lines-single') ? container : col;
        const elRect = el.getBoundingClientRect();
        const scrollerRect = scroller.getBoundingClientRect();
        const target = scroller.scrollTop + (elRect.top - scrollerRect.top)
          - scroller.clientHeight / 2 + elRect.height / 2;
        try {
          scroller.scrollTo({ top: Math.max(0, target), behavior: forceScroll ? 'auto' : 'smooth' });
        } catch (_) {
          scroller.scrollTop = Math.max(0, target);
        }
      }
    }
    return;
  }
  if (!state.lyrics.synced || !state.lyrics.lines.length) return;
  const lineEls = $$('.lrc-line', container);
  if (!lineEls.length) return;
  const currentMs = (player.audio.currentTime || 0) * 1000;
  const offset = Number(state.lyrics.offsetMs || 0);
  let active = -1;
  for (let i = 0; i < state.lyrics.lines.length; i += 1) {
    if (state.lyrics.lines[i].timeMs + offset <= currentMs + 40) active = i;
    else break;
  }
  if (active === state.lyrics.activeIndex && !forceScroll) return;
  state.lyrics.activeIndex = active;
  lineEls.forEach((el, idx) => {
    el.classList.toggle('current', idx === active);
    el.classList.toggle('past', idx < active);
  });
  if (active >= 0 && !$('#full-player').classList.contains('hidden')) {
    const el = lineEls[active];
    const top = el.offsetTop - container.clientHeight / 2 + el.clientHeight / 2;
    try {
      container.scrollTo({ top: Math.max(0, top), behavior: forceScroll ? 'auto' : 'smooth' });
    } catch (_) {
      container.scrollTop = Math.max(0, top);
    }
  }
}

function seekToLyricLine(index) {
  const line = state.lyrics.lines[index];
  if (!line) return;
  const targetSeconds = Math.max(0, (line.timeMs + Number(state.lyrics.offsetMs || 0)) / 1000);
  player.audio.currentTime = targetSeconds;
  updateLyricsHighlight(true);
  updateSeekAndVolumeControls();
}

function maybeAutoFetchLyrics(reason = 'open') {
  const songId = (player.current && player.current.id) || state.lyrics.songId;
  if (!songId || state.lyrics.loading || state.lyrics.text) return;
  if (state.lyrics.attempted.has(songId)) return;
  if (reason === 'track' && !(state.settings && state.settings.auto_fetch_lyrics)) return;
  fetchCurrentLyrics('auto', true);
}

async function fetchCurrentLyrics(provider, silent = false) {
  const songId = (player.current && player.current.id) || state.lyrics.songId;
  if (!songId) {
    toast('Play a track first.', 'error');
    return;
  }
  const chosen = provider || 'lrclib';
  state.lyrics.attempted.add(songId);
  state.lyrics.loading = true;
  updateLyricsHeader();
  renderLyricsDisplay();
  const fetchBtn = $('#fetch-lyrics-btn');
  if (fetchBtn) {
    fetchBtn.disabled = true;
    fetchBtn.textContent = 'Fetching…';
  }
  try {
    const data = await api(`/api/songs/${encodeURIComponent(songId)}/lyrics/fetch`, {
      method: 'POST',
      body: { provider: chosen },
    });
    if (state.lyrics.songId !== songId) return null;
    applyLyricsPayload(data);
    if (data.found) {
      if (!silent) {
        const kind = data.lyrics && data.lyrics.includes('[') ? 'synced' : 'plain text';
        toast(`Lyrics fetched from ${lyricSourceLabel(data.lyrics_source)} (${kind}).`, 'success');
      }
      // Keep playlist track list lyric marker in sync without a full refresh.
      if (state.currentPlaylist) {
        const song = (state.currentPlaylist.songs || []).find((s) => s.id === songId);
        if (song) {
          song.has_lyrics = true;
          song.lyrics_source = data.lyrics_source;
          song.lyrics_edited = !!data.lyrics_edited;
        }
      }
    } else {
      state.lyrics.loading = false;
      updateLyricsHeader();
      renderLyricsDisplay();
      if (!silent) toast('No lyrics found on LRCLIB (lrclib.net) for this track.', 'error');
    }
    return data;
  } catch (err) {
    if (state.lyrics.songId === songId) {
      state.lyrics.loading = false;
      updateLyricsHeader();
      renderLyricsDisplay();
    }
    showError(err);
    return null;
  } finally {
    if (fetchBtn) {
      fetchBtn.disabled = false;
      fetchBtn.textContent = 'Fetch LRCLIB';
    }
  }
}

async function ensurePlayerSyncedLyrics(songId, label) {
  if (state.lyrics.synced && state.lyrics.lines.length) return true;
  if (!state.lyrics.text) {
    const fetched = await fetchCurrentLyrics('lrclib', true);
    if (state.lyrics.songId !== songId) return false;
    if (!fetched || !fetched.found) {
      toast('No synced lyrics found on LRCLIB (lrclib.net) for this track.', 'error', 4200);
      return false;
    }
  }
  if (!state.lyrics.synced || !state.lyrics.lines.length) {
    toast(`${label} needs timed lyrics. Fetch LRCLIB lyrics or add timings with Edit / Sync first.`, 'error', 4200);
    return false;
  }
  return true;
}

async function savePlayerAlignedLyrics(songId, result, source, label) {
  const corrected = Array.isArray(result.corrected) ? result.corrected : [];
  const finalLines = corrected
    .map((item) => ({
      timeMs: Math.max(0, Math.round(Number(item.time_ms) || 0)),
      text: String(item.text || ''),
    }))
    .filter((item) => item.text.trim().length > 0);
  if (!finalLines.length) {
    toast(`${label} returned no lyric lines.`, 'error');
    return null;
  }
  const data = await api(`/api/songs/${encodeURIComponent(songId)}/lyrics`, {
    method: 'PUT',
    body: { lyrics: toLrcString(finalLines), offset_ms: 0, edited: true, source },
  });
  if (state.lyrics.songId !== songId) return null;
  applyLyricsPayload(data);
  if (state.currentPlaylist) {
    const song = (state.currentPlaylist.songs || []).find((s) => s.id === songId);
    if (song) {
      song.has_lyrics = true;
      song.lyrics_source = data.lyrics_source || source;
      song.lyrics_edited = true;
      song.lyrics_offset_ms = 0;
    }
  }
  return data;
}

async function runPlayerRigidSync() {
  const songId = state.lyrics.songId || (player.current && player.current.id);
  if (!songId) {
    toast('Play a track first.', 'error');
    return;
  }
  if (state.lyrics.rigidSyncing || state.lyrics.nonrigidSyncing) return;
  if (state.lyrics.loading) {
    toast('Lyrics are still loading — try again in a moment.', 'info');
    return;
  }
  state.lyrics.rigidSyncing = true;
  updateLyricsHeader();
  try {
    if (!(await ensurePlayerSyncedLyrics(songId, 'Rigid sync'))) return;
    if (state.lyrics.songId !== songId) return;
    const lines = state.lyrics.lines.map((line) => ({ time_ms: line.timeMs, text: line.text }));
    const result = await api(`/api/songs/${encodeURIComponent(songId)}/rigid-align`, {
      method: 'POST',
      body: { lines },
    });
    if (state.lyrics.songId !== songId) return;
    const data = await savePlayerAlignedLyrics(songId, result, 'rigid-align', 'Rigid align');
    if (!data) return;
    const shiftMs = Math.round(Number(result.shift_ms) || 0);
    const confidence = result.confidence || {};
    const score = confidence.score !== undefined ? confidence.score : '?';
    const level = confidence.level || 'unknown';
    const review = confidence.review_recommended ? ' · review recommended' : '';
    toast(
      `Lyrics synced with rigid aligner best model: shift ${shiftMs >= 0 ? '+' : ''}${shiftMs} ms · confidence ${score}/100 (${level})${review}`,
      confidence.review_recommended ? 'info' : 'success',
      4400
    );
  } catch (err) {
    showError(err);
  } finally {
    state.lyrics.rigidSyncing = false;
    updateLyricsHeader();
  }
}

async function runPlayerNonrigidSync() {
  const songId = state.lyrics.songId || (player.current && player.current.id);
  if (!songId) {
    toast('Play a track first.', 'error');
    return;
  }
  if (state.lyrics.rigidSyncing || state.lyrics.nonrigidSyncing) return;
  if (state.lyrics.loading) {
    toast('Lyrics are still loading — try again in a moment.', 'info');
    return;
  }
  state.lyrics.nonrigidSyncing = true;
  updateLyricsHeader();
  try {
    if (!(await ensurePlayerSyncedLyrics(songId, 'Non-rigid sync'))) return;
    if (state.lyrics.songId !== songId) return;
    const lines = state.lyrics.lines.map((line) => ({ time_ms: line.timeMs, text: line.text }));
    const result = await api(`/api/songs/${encodeURIComponent(songId)}/nonrigid-align`, {
      method: 'POST',
      body: { lines },
    });
    if (state.lyrics.songId !== songId) return;
    const data = await savePlayerAlignedLyrics(songId, result, 'nonrigid-align', 'Non-rigid align');
    if (!data) return;
    const confidence = result.confidence || {};
    const score = confidence.score !== undefined ? confidence.score : '?';
    const anchor = result.anchor || confidence.anchor || 'rough';
    const variants = result.ensemble ? 'A+B' : 'best';
    toast(
      `Lyrics synced with non-rigid best models (${variants}): anchor ${anchor} · posterior ${score}% · ${lines.length} lines`,
      'success',
      4600
    );
  } catch (err) {
    showError(err);
  } finally {
    state.lyrics.nonrigidSyncing = false;
    updateLyricsHeader();
  }
}

function setLyricsOffsetValue(value) {
  const songId = state.lyrics.songId;
  if (!songId) return;
  const clamped = Math.max(-600000, Math.min(600000, Math.round(Number(value) || 0)));
  state.lyrics.offsetMs = clamped;
  updateLyricsHeader();
  updateLyricsHighlight(true);
  api(`/api/songs/${encodeURIComponent(songId)}/lyrics/offset`, {
    method: 'PUT',
    body: { offset_ms: clamped },
  }).catch((err) => console.warn('Could not save lyrics offset', err));
  if (state.currentPlaylist) {
    const song = (state.currentPlaylist.songs || []).find((s) => s.id === songId);
    if (song) song.lyrics_offset_ms = clamped;
  }
}

function adjustLyricsOffset(delta) {
  setLyricsOffsetValue(Number(state.lyrics.offsetMs || 0) + delta);
}

// -- Lyrics editor modal ----------------------------------------------------

function openLyricsEditor() {
  const songId = (player.current && player.current.id) || state.lyrics.songId;
  if (!songId) {
    toast('Play a track before editing lyrics.', 'error');
    return;
  }
  if (state.lyrics.loading) {
    toast('Lyrics are still loading — try again in a moment.', 'info');
    return;
  }
  state.editor.songId = songId;
  const parsed = parseLrc(state.lyrics.text || '');
  state.editor.lines = parsed.synced
    ? parsed.lines.map((line) => ({ timeMs: line.timeMs, text: line.text }))
    : [];
  state.editor.rawMode = !parsed.synced;
  state.editor.rawText = state.lyrics.text || '';
  $('#lyrics-modal').classList.remove('hidden');
  renderLyricsEditor();
}

function syncEditorFromDom() {
  if (state.editor.rawMode) {
    const textarea = $('#lyrics-raw-textarea');
    if (textarea) state.editor.rawText = textarea.value;
    return;
  }
  const rows = $$('#lyrics-editor-lines .lyrics-editor-row');
  const lines = [];
  for (const row of rows) {
    const timeInput = $('.line-time', row);
    const textInput = $('.line-text', row);
    if (!timeInput || !textInput) continue;
    const timeMs = parseTimestampToMs(timeInput.value);
    const text = textInput.value.trim();
    if (timeMs === null) continue;
    lines.push({ timeMs, text });
  }
  state.editor.lines = lines;
}

function renderLyricsEditor() {
  const linesContainer = $('#lyrics-editor-lines');
  const rawTextarea = $('#lyrics-raw-textarea');
  const toggleBtn = $('#lyrics-toggle-raw');
  const addBtn = $('#lyrics-add-line');
  const hint = $('#lyrics-edit-hint');
  if (state.editor.rawMode) {
    linesContainer.classList.add('hidden');
    rawTextarea.classList.remove('hidden');
    rawTextarea.value = state.editor.rawText;
    toggleBtn.textContent = 'Line editor';
    if (addBtn) addBtn.classList.add('hidden');
    if (hint) hint.textContent = 'Raw mode: plain lyrics or LRC text.';
    return;
  }
  rawTextarea.classList.add('hidden');
  linesContainer.classList.remove('hidden');
  toggleBtn.textContent = 'Raw LRC';
  if (addBtn) addBtn.classList.remove('hidden');
  if (hint) hint.textContent = state.editor.lines.length ? '' : 'No timed lines yet. Click “+ Line at current time”.';
  if (!state.editor.lines.length) {
    linesContainer.innerHTML = '<div class="muted" style="padding:14px;text-align:center">No lines yet. Add one at the current playback time, or switch to Raw LRC to paste lyrics.</div>';
    return;
  }
  linesContainer.innerHTML = state.editor.lines
    .map(
      (line, idx) => `
      <div class="lyrics-editor-row" data-index="${idx}">
        <input class="line-time" type="text" value="${esc(formatLrcTimestamp(line.timeMs))}" spellcheck="false" aria-label="Timestamp">
        <input class="line-text" type="text" value="${esc(line.text)}" placeholder="Lyric text" aria-label="Lyric text">
        <button class="btn tiny" type="button" data-editor-action="now" title="Set to current playback time">Now</button>
        <button class="btn tiny ghost" type="button" data-editor-action="delete" title="Delete line">✕</button>
      </div>`
    )
    .join('');
}

function shiftEditorLines(deltaMs) {
  if (state.editor.rawMode) {
    const raw = $('#lyrics-raw-textarea').value;
    const parsed = parseLrc(raw);
    if (parsed.synced) {
      parsed.lines.forEach((line) => {
        line.timeMs = Math.max(0, line.timeMs + deltaMs);
      });
      state.editor.rawText = toLrcString(parsed.lines);
      $('#lyrics-raw-textarea').value = state.editor.rawText;
      toast(`Shifted all timestamps by ${deltaMs > 0 ? '+' : ''}${deltaMs} ms.`, 'success', 1600);
    } else {
      toast('Switch to Line editor to shift timestamps.', 'info');
    }
    return;
  }
  syncEditorFromDom();
  state.editor.lines.forEach((line) => {
    line.timeMs = Math.max(0, line.timeMs + deltaMs);
  });
  renderLyricsEditor();
  toast(`Shifted all lines by ${deltaMs > 0 ? '+' : ''}${deltaMs} ms.`, 'success', 1600);
}

function addEditorLineAtCurrentTime() {
  if (state.editor.rawMode) {
    const raw = $('#lyrics-raw-textarea').value;
    const parsed = parseLrc(raw);
    if (parsed.synced) {
      state.editor.lines = parsed.lines;
      state.editor.rawMode = false;
    } else {
      state.editor.rawText = raw;
      toast('Paste LRC with [mm:ss.xx] timestamps first, or use Raw LRC.', 'info');
      return;
    }
  } else {
    syncEditorFromDom();
  }
  const timeMs = Math.max(0, Math.round((player.audio.currentTime || 0) * 1000));
  state.editor.lines.push({ timeMs, text: 'New line' });
  state.editor.lines.sort((a, b) => a.timeMs - b.timeMs);
  renderLyricsEditor();
  const rows = $$('#lyrics-editor-lines .lyrics-editor-row');
  if (rows.length) {
    const target = rows.find((row) => {
      const input = $('.line-time', row);
      return input && parseTimestampToMs(input.value) === timeMs;
    }) || rows[rows.length - 1];
    const textInput = $('.line-text', target);
    if (textInput) {
      textInput.focus();
      textInput.select();
    }
  }
}

function toggleRawEditorMode() {
  if (state.editor.rawMode) {
    const parsed = parseLrc($('#lyrics-raw-textarea').value || '');
    if (!parsed.synced) {
      toast('No LRC timestamps found. Keep Raw mode for plain lyrics, or add [mm:ss.xx] timestamps.', 'info');
      state.editor.rawText = $('#lyrics-raw-textarea').value || '';
      return;
    }
    state.editor.lines = parsed.lines.map((line) => ({ timeMs: line.timeMs, text: line.text }));
    state.editor.rawMode = false;
  } else {
    syncEditorFromDom();
    state.editor.rawText = toLrcString(state.editor.lines);
    state.editor.rawMode = true;
  }
  renderLyricsEditor();
}

async function saveLyricsEditor() {
  const songId = state.editor.songId;
  if (!songId) return;
  let text;
  if (state.editor.rawMode) {
    text = $('#lyrics-raw-textarea').value;
  } else {
    syncEditorFromDom();
    text = toLrcString(state.editor.lines);
  }
  const lyrics = text && text.trim() ? text.trim() : null;
  try {
    const data = await api(`/api/songs/${encodeURIComponent(songId)}/lyrics`, {
      method: 'PUT',
      body: { lyrics, edited: true },
    });
    closeModal('lyrics-modal');
    if (state.lyrics.songId === songId) {
      applyLyricsPayload(data);
    }
    if (state.currentPlaylist) {
      const song = (state.currentPlaylist.songs || []).find((s) => s.id === songId);
      if (song) {
        song.has_lyrics = !!lyrics;
        song.lyrics_edited = true;
      }
      if (state.view === 'playlist') renderTrackList(state.currentPlaylist);
    }
    toast('Lyrics saved.', 'success');
  } catch (err) {
    showError(err);
  }
}

// ---------------------------------------------------------------------------
// Search
// ---------------------------------------------------------------------------

async function runSearch(event) {
  if (event) event.preventDefault();
  const query = $('#search-input').value.trim();
  const container = $('#search-results');
  if (!query) {
    state.searchResults = null;
    container.innerHTML = '<div class="empty-state">Type something to search your library.</div>';
    return;
  }
  container.innerHTML = '<div class="empty-state">Searching…</div>';
  try {
    const data = await api(`/api/search?q=${encodeURIComponent(query)}`);
    state.searchResults = data;
    renderSearchResults();
  } catch (err) {
    container.innerHTML = '';
    showError(err);
  }
}

function playAllPlaylist() {
  if (!state.currentPlaylist) return;
  const downloaded = (state.currentPlaylist.songs || []).filter((s) => s.downloaded);
  if (!downloaded.length) {
    toast('No downloaded tracks in this playlist yet.', 'error');
    return;
  }
  startPlaybackQueue(downloaded, 0, {});
}

function renderSearchResults() {
  const container = $('#search-results');
  const data = state.searchResults;
  if (!data) return;
  const playlists = data.playlists || [];
  const songs = data.songs || [];
  if (!playlists.length && !songs.length) {
    container.innerHTML = `<div class="empty-state"><div class="empty-icon">⌕</div><h3>No matches</h3><p class="muted">Nothing in your library matches “${esc(data.query || '')}”.</p></div>`;
    return;
  }
  const hideFailed = !!(state.settings && state.settings.hide_failed_songs);
  let html = '';
  if (playlists.length) {
    html += `
      <div class="search-section">
        <h2>Playlists <span class="pill">${playlists.length}</span></h2>
        <div class="search-result-list">
          ${playlists
            .map(
              (p) => `
            <div class="search-row" data-search-playlist-id="${esc(p.id)}">
              ${coverMarkup(p.cover_url, 'square', '♪')}
              <div class="search-row-main">
                <div class="search-row-title">${esc(p.name || 'Untitled')}</div>
                <div class="search-row-sub">${esc(p.owner || 'Public playlist')} · ${Number(p.song_count || p.track_count || 0)} tracks · ${Number(p.downloaded_count || 0)} downloaded</div>
              </div>
              <span class="muted small">${esc(String(p.origin || ''))}</span>
            </div>`
            )
            .join('')}
        </div>
      </div>`;
  }
  const visibleSongs = songs.filter((s) => !(hideFailed && s.status === 'FAILED' && !s.downloaded));
  if (visibleSongs.length) {
    html += `
      <div class="search-section">
        <h2>Tracks <span class="pill">${visibleSongs.length}</span></h2>
        <div class="search-result-list">
          ${visibleSongs
            .map(
              (s) => `
            <div class="search-row" data-search-song-id="${esc(s.song_id)}" data-search-playlist-id="${esc(s.playlist_id)}">
              ${coverMarkup(s.cover_url, 'square', '♪')}
              <div class="search-row-main">
                <div class="search-row-title">${esc(s.title || 'Untitled')}</div>
                <div class="search-row-sub">${esc(s.artists || 'Unknown artist')} · ${esc(s.playlist_name || '')}${s.album ? ' · ' + esc(s.album) : ''}</div>
              </div>
              <div class="track-actions">
                ${s.downloaded
                  ? `<button class="mini-icon-btn" data-search-action="play" title="Play from playlist">▶</button>
                     <button class="mini-icon-btn" data-search-action="queue" title="Add to queue">＋</button>`
                  : '<span class="status-badge">Not downloaded</span>'}
              </div>
            </div>`
            )
            .join('')}
        </div>
      </div>`;
  }
  container.innerHTML = html;
}

// ---------------------------------------------------------------------------
// Settings and diagnostics
// ---------------------------------------------------------------------------

function renderSettingsForm() {
  const settings = state.settings;
  if (!settings) return;
  const bitrateSelect = $('#setting-bitrate');
  if (bitrateSelect) {
    const bitrates = settings.allowed_bitrates || [128, 192, 320];
    bitrateSelect.innerHTML = bitrates
      .map((b) => `<option value="${b}">${b} kbps${Number(b) === 320 ? ' (best)' : ''}</option>`)
      .join('');
    bitrateSelect.value = String(settings.default_bitrate || '320');
  }
  const concurrency = $('#setting-concurrency');
  if (concurrency) {
    concurrency.max = String(settings.max_concurrency || 8);
    concurrency.value = String(settings.concurrent_downloads || 3);
  }
  const storage = $('#setting-storage');
  if (storage) storage.value = settings.storage_dir || '';
  const ytdlpArgs = $('#setting-ytdlp-args');
  if (ytdlpArgs) ytdlpArgs.value = settings.yt_dlp_args || '';
  const map = {
    'setting-auto-download': 'auto_download_on_add',
    'setting-auto-lyrics': 'auto_fetch_lyrics',
    'setting-loop-playlists': 'loop_playlists',
    'setting-hide-failed': 'hide_failed_songs',
  };
  for (const [id, key] of Object.entries(map)) {
    const input = document.getElementById(id);
    if (input) input.checked = !!settings[key];
  }
  const status = $('#settings-status');
  if (status) status.textContent = '';
}

async function loadSettings() {
  try {
    state.settings = await api('/api/settings');
    renderSettingsForm();
  } catch (err) {
    showError(err);
  }
  loadDiagnostics();
}

async function saveSettingsForm(event) {
  event.preventDefault();
  const status = $('#settings-status');
  if (status) status.textContent = 'Saving…';
  const payload = {
    default_bitrate: $('#setting-bitrate').value,
    concurrent_downloads: Number($('#setting-concurrency').value),
    storage_dir: $('#setting-storage').value.trim(),
    yt_dlp_args: $('#setting-ytdlp-args').value.trim(),
    auto_download_on_add: $('#setting-auto-download').checked,
    auto_fetch_lyrics: $('#setting-auto-lyrics').checked,
    loop_playlists: $('#setting-loop-playlists').checked,
    hide_failed_songs: $('#setting-hide-failed').checked,
  };
  try {
    state.settings = await api('/api/settings', { method: 'PUT', body: payload });
    renderSettingsForm();
    if (status) status.textContent = 'Saved.';
    toast('Settings saved.', 'success');
    if (state.currentPlaylist && state.view === 'playlist') {
      renderTrackList(state.currentPlaylist);
      updatePlayingHighlight();
    }
  } catch (err) {
    if (status) status.textContent = '';
    showError(err);
  }
}

async function loadDiagnostics() {
  const panel = $('#diagnostics-panel');
  if (!panel) return;
  panel.textContent = 'Loading diagnostics…';
  try {
    const data = await api('/api/diagnostics');
    const libs = data.libraries || [];
    const ffmpeg = data.ffmpeg || {};
    const jsRuntime = data.js_runtime || {};
    const disk = data.disk;
    const diskText = disk ? `${fmtBytes(disk.free)} free of ${fmtBytes(disk.total)}` : 'unavailable';
    const jsLabel = jsRuntime.available
      ? (jsRuntime.deno || jsRuntime.node || jsRuntime.bun || jsRuntime.qjs || jsRuntime.configured_path || 'Available')
      : 'Missing (install Deno or Node.js ≥22 for YouTube)';
    panel.innerHTML = `
      <div class="diag-grid">
        <div class="diag-box"><div class="diag-box-label">Python</div><div class="diag-box-value">${esc(data.python_version || '?')} · ${esc(data.implementation || '')}</div></div>
        <div class="diag-box"><div class="diag-box-label">ffmpeg</div><div class="diag-box-value ${ffmpeg.available ? 'diag-ok' : 'diag-missing'}">${ffmpeg.available ? 'Available' : 'Missing'} <span class="muted small">(${esc(ffmpeg.path || '')})</span></div></div>
        <div class="diag-box"><div class="diag-box-label">YouTube JS runtime</div><div class="diag-box-value ${jsRuntime.available ? 'diag-ok' : 'diag-missing'}">${esc(jsLabel)}</div></div>
        <div class="diag-box"><div class="diag-box-label">Music storage</div><div class="diag-box-value">${esc(data.storage_dir || '')}</div></div>
        <div class="diag-box"><div class="diag-box-label">Disk</div><div class="diag-box-value">${esc(diskText)}</div></div>
      </div>
      <table class="diag-table">
        <thead><tr><th>Library</th><th>Version</th><th>Status</th><th>Source</th></tr></thead>
        <tbody>
          ${libs
            .map(
              (lib) => `
            <tr>
              <td><strong>${esc(lib.name)}</strong></td>
              <td>${esc(lib.version || '')}</td>
              <td class="${lib.error ? 'diag-missing' : 'diag-ok'}">${lib.error ? 'Missing' : 'OK'}</td>
              <td class="diag-source">${esc(lib.source || '')}</td>
            </tr>`
            )
            .join('')}
        </tbody>
      </table>`;
  } catch (err) {
    panel.innerHTML = `<div class="notice error">${esc(err.message || String(err))}</div>`;
  }
}

async function runCleanup() {
  const btn = $('#cleanup-btn');
  if (btn) btn.disabled = true;
  try {
    const data = await api('/api/maintenance/cleanup', {
      method: 'POST',
      body: { age_seconds: 0 },
    });
    toast(`Removed ${data.removed || 0} temporary file(s).`, 'success');
  } catch (err) {
    showError(err);
  } finally {
    if (btn) btn.disabled = false;
  }
}

// ---------------------------------------------------------------------------
// Polling: download queue + live playlist updates
// ---------------------------------------------------------------------------

let pollScheduled = false;

function startPollingSoon() {
  pollQueue();
}

async function pollQueue() {
  if (state.pollBusy) return;
  state.pollBusy = true;
  try {
    const snapshot = await api('/api/queue');
    state.queueSnapshot = snapshot;
    updateSidebarQueue(snapshot);
    renderDownloadQueue();
    const tasks = snapshot.tasks || [];
    const activeTasks = tasks.filter((t) => t.state === 'queued' || t.state === 'running');
    const hasActive = activeTasks.length > 0 || Number(snapshot.active_count || 0) > 0 || Number(snapshot.pending_count || 0) > 0;
    const sig = tasks.map((t) => `${t.song_id}:${t.state}`).join('|');

    if (state.view === 'playlist' && state.currentPlaylist) {
      const playlistId = state.currentPlaylist.id;
      const playlistActive = activeTasks.some((t) => t.playlist_id === playlistId);
      if (playlistActive || state.wasQueueActiveForPlaylist === playlistId) {
        await loadPlaylistDetail(playlistId, { silent: true });
      }
      state.wasQueueActiveForPlaylist = playlistActive ? playlistId : null;
    }
    if (state.view === 'library') {
      if (sig !== state.lastQueueSig && (hasActive || state.wasQueueActive)) {
        await loadLibrary(false);
      }
    }
    state.lastQueueSig = sig;
    state.wasQueueActive = hasActive;
  } catch (err) {
    // Server may be restarting; keep quiet in the console only.
    console.warn('Queue poll failed', err);
  } finally {
    state.pollBusy = false;
  }
}

// ---------------------------------------------------------------------------
// Modal helpers / event wiring
// ---------------------------------------------------------------------------

function closeModal(id) {
  const el = document.getElementById(id);
  if (el) el.classList.add('hidden');
  if (id === 'asr-modal') {
    const audio = document.getElementById('asr-inspector-audio');
    if (audio) audio.pause();
  }
}

function closeAllOverlays() {
  closeModal('metadata-modal');
  closeModal('lyrics-modal');
  closeModal('asr-modal');
  closeModal('sleep-modal');
  closeFullPlayer();
  closeQueueDrawer();
}

function isTypingTarget(target) {
  if (!target) return false;
  const tag = String(target.tagName || '').toLowerCase();
  return tag === 'input' || tag === 'textarea' || tag === 'select' || target.isContentEditable;
}

function bindEvents() {
  // Navigation
  for (const btn of $$('.nav-btn')) {
    btn.addEventListener('click', () => showView(btn.dataset.view));
  }

  // Add playlist
  $('#add-playlist-form').addEventListener('submit', (event) => {
    event.preventDefault();
    previewPlaylist($('#add-url-input').value.trim());
  });
  $('#preview-panel').addEventListener('click', (event) => {
    const btn = event.target.closest('[data-preview-action]');
    if (!btn) return;
    const action = btn.dataset.previewAction;
    if (action === 'save') savePreviewPlaylist(btn.dataset.auto === '1');
    else if (action === 'open') {
      if (btn.dataset.playlistId) {
        state.preview = null;
        $('#preview-panel').classList.add('hidden');
        openPlaylist(btn.dataset.playlistId);
      }
    } else if (action === 'cancel') {
      state.preview = null;
      $('#preview-panel').classList.add('hidden');
      $('#preview-panel').innerHTML = '';
    }
  });

  // Library cards
  $('#playlist-grid').addEventListener('click', (event) => {
    const card = event.target.closest('[data-playlist-id]');
    if (!card) return;
    const playlistId = card.dataset.playlistId;
    const actionBtn = event.target.closest('[data-card-action]');
    if (actionBtn) {
      event.stopPropagation();
      const action = actionBtn.dataset.cardAction;
      if (action === 'sync') syncPlaylist(playlistId);
      else if (action === 'delete') deletePlaylistById(playlistId);
      return;
    }
    openPlaylist(playlistId);
  });

  // Playlist detail
  $('#playlist-back').addEventListener('click', () => showView('library'));
  $('#playlist-toolbar').addEventListener('click', (event) => {
    const btn = event.target.closest('[data-playlist-action]');
    if (!btn || !state.currentPlaylist) return;
    const action = btn.dataset.playlistAction;
    const playlistId = state.currentPlaylist.id;
    if (action === 'play-all') playAllPlaylist();
    else if (action === 'download-all') downloadAllPlaylist();
    else if (action === 'sync') syncPlaylist(playlistId);
    else if (action === 'rename') renameCurrentPlaylist();
    else if (action === 'delete') deletePlaylistById(playlistId);
  });
  $('#playlist-toolbar').addEventListener('change', (event) => {
    if (event.target && event.target.id === 'playlist-sort') {
      sortCurrentPlaylist(event.target.value);
    }
  });
  $('#track-list').addEventListener('click', (event) => {
    const row = event.target.closest('.track-row');
    if (!row) return;
    const songId = row.dataset.songId;
    const actionEl = event.target.closest('[data-track-action]');
    const playlist = state.currentPlaylist;
    if (actionEl) {
      event.stopPropagation();
      const action = actionEl.dataset.trackAction;
      if (action === 'download') downloadSongById(songId);
      else if (action === 'lyrics') playFromPlaylist(songId, { openLyrics: true });
      else if (action === 'edit') openMetadataModal(songId);
      else if (action === 'up') moveSongById(songId, 'up');
      else if (action === 'down') moveSongById(songId, 'down');
      else if (action === 'delete') deleteSongById(songId);
      else if (action === 'queue') addSongToPlaybackQueue(songId);
      return;
    }
    if (playlist) {
      const song = (playlist.songs || []).find((s) => s.id === songId);
      if (song && !song.downloaded) {
        toast('Download this track before playing it.', 'error', 1800);
        return;
      }
      playFromPlaylist(songId);
    }
  });

  // Search
  $('#search-form').addEventListener('submit', runSearch);
  $('#search-results').addEventListener('click', async (event) => {
    const actionBtn = event.target.closest('[data-search-action]');
    const row = event.target.closest('[data-search-song-id]');
    if (row) {
      const songId = row.dataset.searchSongId;
      const playlistId = row.dataset.searchPlaylistId;
      if (actionBtn) {
        event.stopPropagation();
        if (actionBtn.dataset.searchAction === 'queue') {
          addSongToPlaybackQueue(songId);
          return;
        }
        if (actionBtn.dataset.searchAction === 'play') {
          await openPlaylist(playlistId);
          if (state.currentPlaylist && (state.currentPlaylist.songs || []).some((s) => s.id === songId)) {
            playFromPlaylist(songId);
          }
          return;
        }
      }
      await openPlaylist(playlistId);
      const current = state.currentPlaylist && (state.currentPlaylist.songs || []).find((s) => s.id === songId);
      if (current && current.downloaded) playFromPlaylist(songId);
      return;
    }
    const playlistRow = event.target.closest('[data-search-playlist-id]');
    if (playlistRow) {
      await openPlaylist(playlistRow.dataset.searchPlaylistId);
    }
  });

  // Settings
  $('#settings-form').addEventListener('submit', saveSettingsForm);
  $('#cleanup-btn').addEventListener('click', runCleanup);
  $('#diag-refresh-btn').addEventListener('click', loadDiagnostics);

  // Player actions (delegated so both the bottom bar and full player work)
  document.addEventListener('click', (event) => {
    const actionEl = event.target.closest('[data-player-action]');
    if (actionEl) {
      const action = actionEl.dataset.playerAction;
      if (action === 'toggle') togglePlay();
      else if (action === 'next') playNext(true);
      else if (action === 'prev') playPrevious();
      else if (action === 'shuffle') setShuffle(!player.shuffle);
      else if (action === 'repeat') cycleRepeat();
      else if (action === 'mute') {
        player.muted = !player.muted;
        player.audio.muted = player.muted;
        updatePlayerDisplays();
      }
    }
  });

  // Open/close player / queue / sleep
  $('#open-lyrics-btn').addEventListener('click', () => openFullPlayer());
  $('#open-player-cover').addEventListener('click', () => openFullPlayer());
  $('#open-full-player-btn').addEventListener('click', () => openFullPlayer());
  $('#close-full-player').addEventListener('click', closeFullPlayer);
  $('#open-queue-btn').addEventListener('click', () => openQueueDrawer('playback'));
  $('#sidebar-queue-card').addEventListener('click', () => openQueueDrawer('downloads'));
  $('#close-queue-drawer').addEventListener('click', closeQueueDrawer);
  for (const tabBtn of $$('[data-queue-tab]')) {
    tabBtn.addEventListener('click', () => switchQueueTab(tabBtn.dataset.queueTab));
  }
  $('#playback-queue-list').addEventListener('click', (event) => {
    const item = event.target.closest('[data-order-pos]');
    if (item) jumpToOrderPosition(Number(item.dataset.orderPos));
  });
  $('#queue-pause-btn').addEventListener('click', async () => {
    try {
      state.queueSnapshot = await api('/api/queue/pause', { method: 'POST', body: {} });
      updateSidebarQueue(state.queueSnapshot);
      renderDownloadQueue();
    } catch (err) { showError(err); }
  });
  $('#queue-resume-btn').addEventListener('click', async () => {
    try {
      state.queueSnapshot = await api('/api/queue/resume', { method: 'POST', body: {} });
      updateSidebarQueue(state.queueSnapshot);
      renderDownloadQueue();
    } catch (err) { showError(err); }
  });
  $('#queue-clear-btn').addEventListener('click', async () => {
    if (!window.confirm('Cancel all queued (not yet running) downloads?')) return;
    try {
      state.queueSnapshot = await api('/api/queue/clear', { method: 'POST', body: {} });
      updateSidebarQueue(state.queueSnapshot);
      renderDownloadQueue();
      if (state.currentPlaylist) await loadPlaylistDetail(state.currentPlaylist.id, { force: true });
      toast(`Canceled ${state.queueSnapshot.canceled || 0} queued download(s).`, 'success');
    } catch (err) { showError(err); }
  });

  // Sleep timer
  $('#open-sleep-btn').addEventListener('click', () => {
    updateSleepStatus();
    $('#sleep-modal').classList.remove('hidden');
  });
  document.addEventListener('click', (event) => {
    const sleepBtn = event.target.closest('[data-sleep-minutes]');
    if (sleepBtn) {
      startSleepTimer(Number(sleepBtn.dataset.sleepMinutes));
      closeModal('sleep-modal');
    }
  });
  $('#sleep-custom-start').addEventListener('click', () => {
    startSleepTimer(Number($('#sleep-custom-minutes').value));
    closeModal('sleep-modal');
  });
  $('#sleep-cancel-btn').addEventListener('click', () => cancelSleepTimer());

  // Modal closing (X buttons / backdrop)
  document.addEventListener('click', (event) => {
    const closeBtn = event.target.closest('[data-close-modal]');
    if (closeBtn) {
      closeModal(closeBtn.dataset.closeModal);
      return;
    }
    if (event.target.classList && event.target.classList.contains('modal')) {
      if (event.target.id) closeModal(event.target.id);
      else event.target.classList.add('hidden');
    }
  });
  $('#metadata-form').addEventListener('submit', saveMetadataModal);
  $('#edit-metadata-btn').addEventListener('click', () => {
    if (player.current) openMetadataModal(player.current.id);
  });

  // Lyrics controls
  $('#fetch-lyrics-btn').addEventListener('click', () => fetchCurrentLyrics('lrclib'));
  const rigidSyncBtn = $('#player-rigid-sync-btn');
  if (rigidSyncBtn) rigidSyncBtn.addEventListener('click', runPlayerRigidSync);
  const nonrigidSyncBtn = $('#player-nonrigid-sync-btn');
  if (nonrigidSyncBtn) nonrigidSyncBtn.addEventListener('click', runPlayerNonrigidSync);
  $('#edit-lyrics-btn').addEventListener('click', openLyricsEditor);
  const aiLyricsBtn = $('#ai-lyrics-btn');
  if (aiLyricsBtn) {
    aiLyricsBtn.addEventListener('click', () => {
      if (!player.current || !player.current.id) {
        toast('Play or select a track first.', 'error');
        return;
      }
      openAsrModal(player.current.id);
    });
  }
  $('#offset-minus-500').addEventListener('click', () => adjustLyricsOffset(-500));
  $('#offset-minus-100').addEventListener('click', () => adjustLyricsOffset(-100));
  $('#offset-plus-100').addEventListener('click', () => adjustLyricsOffset(100));
  $('#offset-plus-500').addEventListener('click', () => adjustLyricsOffset(500));
  $('#offset-reset').addEventListener('click', () => setLyricsOffsetValue(0));
  $('#lyrics-display').addEventListener('click', (event) => {
    const line = event.target.closest('.lrc-line');
    if (!line) return;
    if (line.dataset.timeMs !== undefined && line.dataset.playerLineModel) {
      seekPlayerAsrMs(Number(line.dataset.timeMs) || 0);
    } else {
      seekToLyricLine(Number(line.dataset.lineIndex));
    }
  });
  const playerAsrBar = $('#player-asr-bar');
  if (playerAsrBar) {
    playerAsrBar.addEventListener('click', (event) => {
      const btn = event.target.closest('[data-player-asr-view]');
      if (!btn) return;
      setPlayerAsrViewPreference(btn.dataset.playerAsrView);
      renderPlayerAsrBar();
      updateLyricsHeader();
      renderLyricsDisplay();
    });
  }
  $('#lyrics-shift-minus-500').addEventListener('click', () => shiftEditorLines(-500));
  $('#lyrics-shift-minus-100').addEventListener('click', () => shiftEditorLines(-100));
  $('#lyrics-shift-plus-100').addEventListener('click', () => shiftEditorLines(100));
  $('#lyrics-shift-plus-500').addEventListener('click', () => shiftEditorLines(500));
  $('#lyrics-add-line').addEventListener('click', addEditorLineAtCurrentTime);
  $('#lyrics-toggle-raw').addEventListener('click', toggleRawEditorMode);
  $('#save-lyrics-btn').addEventListener('click', saveLyricsEditor);
  $('#lyrics-editor-lines').addEventListener('click', (event) => {
    const btn = event.target.closest('[data-editor-action]');
    if (!btn) return;
    const row = btn.closest('.lyrics-editor-row');
    if (!row) return;
    const index = Number(row.dataset.index);
    syncEditorFromDom();
    if (btn.dataset.editorAction === 'now') {
      if (state.editor.lines[index]) {
        state.editor.lines[index].timeMs = Math.max(0, Math.round((player.audio.currentTime || 0) * 1000));
        state.editor.lines.sort((a, b) => a.timeMs - b.timeMs);
        renderLyricsEditor();
      }
    } else if (btn.dataset.editorAction === 'delete') {
      state.editor.lines.splice(index, 1);
      renderLyricsEditor();
    }
  });

  // Seek bars (bar + full player)
  for (const input of $$('.seek')) {
    input.addEventListener('input', () => {
      player.seeking = true;
      const audio = player.audio;
      const duration = isFinite(audio.duration) && audio.duration > 0 ? audio.duration : 0;
      const preview = duration * (Number(input.value) / 1000);
      for (const id of ['#bar-current-time', '#full-current-time']) {
        const el = $(id);
        if (el) el.textContent = fmtTime(preview);
      }
    });
    input.addEventListener('change', () => {
      const audio = player.audio;
      const duration = isFinite(audio.duration) && audio.duration > 0 ? audio.duration : 0;
      if (duration > 0) audio.currentTime = duration * (Number(input.value) / 1000);
      player.seeking = false;
      updateSeekAndVolumeControls();
      updateLyricsHighlight(true);
    });
  }

  // Volume sliders
  for (const input of $$('.volume')) {
    input.addEventListener('input', () => {
      const value = Number(input.value) / 100;
      player.volume = value;
      if (value > 0) player.muted = false;
      player.audio.volume = value;
      player.audio.muted = player.muted;
      for (const other of $$('.volume')) other.value = String(Math.round(value * 100));
      updatePlayerDisplays();
    });
  }

  // Audio element events
  const audio = player.audio;
  audio.addEventListener('play', updatePlayIcons);
  audio.addEventListener('pause', updatePlayIcons);
  audio.addEventListener('timeupdate', () => {
    updateSeekAndVolumeControls();
    updateLyricsHighlight();
  });
  audio.addEventListener('loadedmetadata', updateSeekAndVolumeControls);
  audio.addEventListener('durationchange', updateSeekAndVolumeControls);
  audio.addEventListener('ended', () => playNext(false));
  audio.addEventListener('error', () => {
    if (player.current && audio.error) {
      toast('Playback error: audio file may be missing or unreadable.', 'error');
    }
  });

  // Keyboard shortcuts
  document.addEventListener('keydown', (event) => {
    if (state.view === 'align') return;
    if (event.key === 'Escape') {
      if (!$('#metadata-modal').classList.contains('hidden') ||
          !$('#lyrics-modal').classList.contains('hidden') ||
          !$('#sleep-modal').classList.contains('hidden')) {
        closeAllOverlays();
      } else if (!$('#queue-drawer').classList.contains('hidden')) {
        closeQueueDrawer();
      } else if (!$('#full-player').classList.contains('hidden')) {
        closeFullPlayer();
      }
      return;
    }
    if (event.code === 'Space' && !isTypingTarget(event.target)) {
      event.preventDefault();
      togglePlay();
    }
  });

  if ('mediaSession' in navigator) {
    try {
      navigator.mediaSession.setActionHandler('play', () => player.audio.play());
      navigator.mediaSession.setActionHandler('pause', () => player.audio.pause());
      navigator.mediaSession.setActionHandler('previoustrack', playPrevious);
      navigator.mediaSession.setActionHandler('nexttrack', () => playNext(true));
    } catch (_) {}
  }
}

// ---------------------------------------------------------------------------
// Align Dataset tab (client-side, uses existing song/lyrics/stream APIs)
// ---------------------------------------------------------------------------

const ALIGN_STORAGE_KEY = 'ghostify.align.dataset.v1';
const ALIGN_REASON_KEY = 'ghostify.align.reason.v1';
const ALIGN_MAX_OFFSET_MS = 3600000;

const alignState = {
  audio: null,
  songs: [],
  loading: false,
  loadedOnce: false,
  candidate: null,
  nextPromise: null,
  offsetMs: 0,
  lines: [],
  lineEls: [],
  lyricsText: null,
  synced: false,
  currentLineIndex: -1,
  loopEnabled: false,
  loopStartMs: 0,
  loopEndMs: 0,
  busy: false,
  seeking: false,
  exporting: false,
  batchRunning: false,
  batchCancel: false,
  sessionSkipped: new Set(),
  pendingRestore: null,
  loadEpoch: 0,
  review: { approved: {}, rejected: {} },
  stats: {
    total_songs: 0,
    downloaded: 0,
    downloading: 0,
    failed: 0,
    missing_lyrics: 0,
  },
  refreshTimer: null,
  loadToken: 0,
};

function loadAlignReview() {
  try {
    const raw = window.localStorage.getItem(ALIGN_STORAGE_KEY);
    if (raw) {
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === 'object') {
        alignState.review = {
          approved: parsed.approved && typeof parsed.approved === 'object' ? parsed.approved : {},
          rejected: parsed.rejected && typeof parsed.rejected === 'object' ? parsed.rejected : {},
        };
      }
    }
  } catch (err) {
    console.warn('Could not load align review state', err);
  }
}

function saveAlignReview() {
  try {
    window.localStorage.setItem(ALIGN_STORAGE_KEY, JSON.stringify(alignState.review));
  } catch (err) {
    console.warn('Could not save align review state', err);
  }
}

function isAlignEligible(song) {
  if (!song || !song.downloaded) return false;
  if (alignState.sessionSkipped.has(song.id)) return false;
  return !alignState.review.approved[song.id] && !alignState.review.rejected[song.id];
}

function alignEligibleSongs(excludeIds) {
  const excluded = excludeIds || [];
  return alignState.songs.filter((song) => isAlignEligible(song) && excluded.indexOf(song.id) < 0);
}

function pickRandomAlignSong(excludeIds) {
  const pool = alignEligibleSongs(excludeIds);
  if (!pool.length) return null;
  // Prefer songs that already have stored lyrics: those can be checked locally
  // and skip the network fetch for missing-lyrics songs.
  const withLyrics = pool.filter((song) => song.has_lyrics);
  const source = withLyrics.length ? withLyrics : pool;
  return source[Math.floor(Math.random() * source.length)];
}

function setAlignStatusMessage(message) {
  const el = $('#align-status-message');
  if (el) el.textContent = message || '';
}

function renderAlignStats() {
  const statsEl = $('#align-stats');
  const approvedCount = Object.keys(alignState.review.approved).length;
  const rejectedCount = Object.keys(alignState.review.rejected).length;
  const autoSkippedCount = Object.keys(alignState.review.rejected).filter(
    (id) => alignState.review.rejected[id] && alignState.review.rejected[id].reason === 'no_timed_lyrics'
  ).length;
  const eligibleCount = alignEligibleSongs().length;
  const stats = alignState.stats;
  const rejectedLabel = autoSkippedCount > 0
    ? `<strong>${autoSkippedCount}</strong> auto-skipped (no timing)`
    : '';
  if (statsEl) {
    if (alignState.loading && !alignState.loadedOnce) {
      statsEl.textContent = 'Loading library…';
    } else {
      const bits = [
        `<strong>${eligibleCount}</strong> ready`,
        `<strong class="align-approved-count">${approvedCount}</strong> approved`,
        `<strong>${rejectedCount}</strong> rejected`,
        `${stats.downloaded} downloaded / ${stats.total_songs} total`,
        `${stats.missing_lyrics} missing lyrics`,
      ];
      if (autoSkippedCount > 0) bits.push(rejectedLabel);
      if (stats.downloading > 0) bits.push(`${stats.downloading} downloading`);
      if (stats.failed > 0) bits.push(`${stats.failed} failed`);
      statsEl.innerHTML = bits.join(' · ');
    }
  }
  const fetchBtn = $('#align-fetch-missing-btn');
  if (fetchBtn) {
    fetchBtn.textContent = alignState.batchRunning
      ? `Fetching lyrics…`
      : `Fetch missing lyrics (${stats.missing_lyrics})`;
    fetchBtn.disabled = alignState.batchRunning || stats.missing_lyrics === 0;
  }
  const exportBtn = $('#align-export-btn');
  if (exportBtn) {
    exportBtn.textContent = alignState.exporting
      ? 'Preparing dataset…'
      : `⤓ Dataset JSONL (${approvedCount})`;
    exportBtn.disabled = alignState.exporting || approvedCount === 0;
  }
  const resetBtn = $('#align-reset-rejected-btn');
  if (resetBtn) resetBtn.disabled = rejectedCount === 0;
  const refreshBtn = $('#align-refresh-btn');
  if (refreshBtn) refreshBtn.disabled = alignState.loading;
  updateAlignButtons();
}

function updateAlignButtons() {
  const approveBtn = $('#align-approve-btn');
  const rejectBtn = $('#align-reject-btn');
  const hasCandidate = !!alignState.candidate;
  const canApprove = hasCandidate && alignState.synced && alignState.lines.length > 0 && !alignState.busy;
  if (approveBtn) approveBtn.disabled = !canApprove;
  if (rejectBtn) rejectBtn.disabled = !hasCandidate || alignState.busy;
  const playBtn = $('#align-play-btn');
  if (playBtn) {
    const paused = !alignState.audio || alignState.audio.paused || !hasCandidate;
    playBtn.textContent = paused ? '▶ Play' : '⏸ Pause';
    playBtn.disabled = !hasCandidate;
  }
  const rigidBtn = $('#align-rigid-btn');
  if (rigidBtn) rigidBtn.disabled = !hasCandidate || !alignState.synced || alignState.busy;
  if (typeof renderAsrBar === 'function') renderAsrBar();
}

function updateAlignOffsetDisplay() {
  const value = Number(alignState.offsetMs || 0);
  const el = $('#align-offset-value');
  if (el) {
    if (String(el.tagName || '').toLowerCase() === 'input') {
      if (document.activeElement !== el) el.value = String(value);
    } else {
      el.textContent = `${value > 0 ? '+' : ''}${value} ms`;
    }
    el.style.color = value === 0 ? 'var(--accent)' : value > 0 ? 'var(--warning)' : 'var(--blue)';
  }
}

function updateAlignLoopButton() {
  const btn = $('#align-loop-btn');
  if (!btn) return;
  btn.classList.toggle('accent-outline', alignState.loopEnabled);
  btn.classList.toggle('primary', false);
  btn.title = alignState.loopEnabled
    ? `Looping ${(alignState.loopStartMs / 1000).toFixed(2)}s – ${(alignState.loopEndMs / 1000).toFixed(2)}s (L)`
    : 'Loop first lyric lines (L)';
}

function recomputeAlignLoop() {
  if (!alignState.synced || !alignState.lines.length) {
    alignState.loopStartMs = 0;
    alignState.loopEndMs = 0;
    updateAlignLoopButton();
    return;
  }
  const offset = Number(alignState.offsetMs || 0);
  const start = Math.max(0, alignState.lines[0].timeMs + offset);
  const idx = Math.min(2, alignState.lines.length - 1);
  let end = alignState.lines[idx].timeMs + offset + 1600;
  if (end <= start + 1500) end = start + 6500;
  alignState.loopStartMs = start;
  alignState.loopEndMs = Math.max(start + 1000, end);
  updateAlignLoopButton();
}

async function loadAlignSongs(options = {}) {
  const silent = !!options.silent;
  if (alignState.loading) return;
  if (silent && alignState.batchRunning) return;
  alignState.loading = true;
  if (!silent) setAlignStatusMessage('Loading library…');
  renderAlignStats();
  try {
    const playlistsPayload = await api('/api/playlists');
    const playlists = playlistsPayload.playlists || [];
    const details = new Array(playlists.length);
    let nextIndex = 0;
    async function worker() {
      while (nextIndex < playlists.length) {
        const idx = nextIndex;
        nextIndex += 1;
        const playlist = playlists[idx];
        try {
          details[idx] = await api(`/api/playlists/${encodeURIComponent(playlist.id)}`);
        } catch (err) {
          details[idx] = null;
        }
      }
    }
    const workerCount = Math.min(4, Math.max(1, playlists.length));
    const workers = [];
    for (let i = 0; i < workerCount; i += 1) workers.push(worker());
    await Promise.all(workers);

    let totalSongs = 0;
    let downloaded = 0;
    let downloading = 0;
    let failed = 0;
    const songs = [];
    for (const detail of details) {
      if (!detail) continue;
      for (const song of detail.songs || []) {
        totalSongs += 1;
        if (song.downloaded) {
          downloaded += 1;
          songs.push({
            ...song,
            playlist_id: detail.id,
            playlist_name: detail.name || '',
            playlist_origin: detail.origin || 'SPOTIFY',
          });
        } else if (song.status === 'FAILED') {
          failed += 1;
        } else if (['PENDING', 'QUEUED', 'DOWNLOADING'].indexOf(song.status) >= 0) {
          downloading += 1;
        }
      }
    }
    alignState.songs = songs;
    alignState.stats = {
      total_songs: totalSongs,
      downloaded: downloaded,
      downloading: downloading,
      failed: failed,
      missing_lyrics: songs.filter((song) => !song.has_lyrics).length,
    };
    alignState.loading = false;
    alignState.loadedOnce = true;
    renderAlignStats();
    if (state.view === 'align' && !alignState.candidate && !alignState.busy) {
      const eligible = alignEligibleSongs();
      if (eligible.length) {
        await loadNextAlignCandidate(null);
      } else if (!silent) {
        showAlignCaughtUp();
      }
    } else if (!silent && !alignState.candidate) {
      showAlignCaughtUp();
    }
  } catch (err) {
    alignState.loading = false;
    renderAlignStats();
    if (!silent) {
      showError(err);
      setAlignStatusMessage('Could not load library: ' + (err.message || err));
    }
  }
}

function showAlignCaughtUp() {
  const audio = alignState.audio;
  if (audio) {
    audio.pause();
    audio.removeAttribute('src');
    audio.load();
  }
  alignState.candidate = null;
  alignState.nextPromise = null;
  alignState.lines = [];
  alignState.lineEls = [];
  alignState.synced = false;
  alignState.lyricsText = null;
  alignState.offsetMs = 0;
  alignState.currentLineIndex = -1;
  $('#align-song-title').textContent = 'No timed lyrics left to review';
  $('#align-song-artist').textContent = 'Refresh the library or re-enable rejected songs to continue';
  $('#align-song-sub').textContent = '';
  $('#align-cover-wrap').innerHTML = '<div class="align-cover placeholder">✓</div>';
  $('#align-lyrics-status').textContent = 'Done';
  $('#align-lyrics-display').innerHTML = '<div class="lyrics-empty muted">No eligible downloaded songs with timed lyrics left. Songs without timed lyrics are skipped automatically.</div>';
  $('#align-retry-lyrics-btn').classList.add('hidden');
  setAlignStatusMessage('');
  updateAlignOffsetDisplay();
  updateAlignButtons();
  renderAlignStats();
}

async function loadAlignCandidateData(song, options = {}) {
  const quiet = !!options.quiet;
  const forceFetch = !!options.forceFetch;
  const skipFetch = !!options.skipFetch;
  const songId = song.id;
  let payload = null;
  let error = null;
  try {
    payload = await api(`/api/songs/${encodeURIComponent(songId)}/lyrics`);
  } catch (err) {
    error = err.message || String(err);
  }
  let lyrics = payload ? payload.lyrics : null;
  let source = payload ? payload.lyrics_source : null;
  let edited = payload ? !!payload.lyrics_edited : false;
  let offsetMs = payload ? Number(payload.lyrics_offset_ms || 0) : 0;

  const parsedExisting = parseLrc(lyrics || '');
  const existingTimed = !!(parsedExisting.synced && parsedExisting.lines.length > 0);
  const shouldFetch = forceFetch || (!lyrics && !skipFetch) || (!!lyrics && !existingTimed && !skipFetch && !options.noUpgrade);
  if (shouldFetch) {
    if (!quiet) {
      setAlignStatusMessage(
        lyrics
          ? `Fetching timed lyrics for “${song.title || 'track'}”…`
          : `Fetching lyrics for “${song.title || 'track'}”…`
      );
    }
    try {
      const fetched = await api(`/api/songs/${encodeURIComponent(songId)}/lyrics/fetch`, {
        method: 'POST',
        body: { provider: 'auto' },
      });
      if (fetched && fetched.found) {
        const fetchedLyrics = fetched.lyrics || null;
        const parsedFetched = parseLrc(fetchedLyrics || '');
        const fetchedTimed = !!(parsedFetched.synced && parsedFetched.lines.length > 0);
        if (!lyrics || fetchedTimed || forceFetch) {
          lyrics = fetchedLyrics;
          source = fetched.lyrics_source;
          edited = !!fetched.lyrics_edited;
          offsetMs = Number(fetched.lyrics_offset_ms || 0);
          song.has_lyrics = !!lyrics;
          song.lyrics_source = source;
          if (fetchedTimed) song._plainOnly = false;
        }
      }
    } catch (err) {
      error = err.message || String(err);
    }
  }

  const parsed = parseLrc(lyrics || '');
  return {
    song,
    lyrics: lyrics || null,
    source: source || null,
    edited: edited,
    offset_ms: offsetMs,
    lines: parsed.lines,
    synced: !!(parsed.synced && parsed.lines.length > 0),
    error: error,
  };
}

function markAlignAutoSkipped(song, reason) {
  if (!song) return;
  const songId = song.id;
  if (alignState.review.approved[songId]) return;
  alignState.review.rejected[songId] = {
    rejectedAt: Date.now(),
    reason: reason || 'no_timed_lyrics',
    title: song.title || '',
    artists: song.artists || '',
    auto: true,
  };
  saveAlignReview();
  renderAlignStats();
}

async function findTimedCandidate(excludeIds, options = {}) {
  const tried = new Set(excludeIds || []);
  let skipped = 0;
  for (let attempts = 0; attempts < 3000; attempts += 1) {
    const pool = alignEligibleSongs(Array.from(tried));
    if (!pool.length) return null;
    const withLyrics = pool.filter((song) => song.has_lyrics && !song._plainOnly);
    const source = withLyrics.length ? withLyrics : pool;
    const song = source[Math.floor(Math.random() * source.length)];
    tried.add(song.id);
    if (options.updateStatus) {
      setAlignStatusMessage(
        `Searching for timed lyrics… checked ${attempts + 1}${skipped ? `, skipped ${skipped} without timing` : ''}`
      );
    }
    const candidate = await loadAlignCandidateData(song, { quiet: true });
    if (candidate.lyrics && candidate.synced && candidate.lines.length > 0) {
      return candidate;
    }
    if (candidate.error) {
      // Network/API failure: skip for this session without permanently rejecting,
      // so a later refresh can retry it.
      alignState.sessionSkipped.add(song.id);
    } else {
      // No lyrics at all, or plain lyrics without timestamps: exclude from the aligner.
      markAlignAutoSkipped(song, 'no_timed_lyrics');
    }
    skipped += 1;
    await new Promise((resolve) => window.setTimeout(resolve, 0));
  }
  return null;
}

function prefetchAlignNext() {
  const currentId = alignState.candidate ? alignState.candidate.song.id : null;
  const excluded = currentId ? [currentId] : [];
  async function findLocalTimed() {
    const tried = new Set(excluded);
    for (let i = 0; i < 3000; i += 1) {
      const pool = alignEligibleSongs(Array.from(tried)).filter((song) => song.has_lyrics && !song._plainOnly);
      if (!pool.length) return null;
      const song = pool[Math.floor(Math.random() * pool.length)];
      tried.add(song.id);
      // Only check lyrics already stored in the DB while the user is aligning
      // the current song; never spend network fetches in the background.
      const candidate = await loadAlignCandidateData(song, { quiet: true, skipFetch: true });
      if (candidate.lyrics && candidate.synced && candidate.lines.length > 0) {
        return candidate;
      }
      if (!candidate.lyrics) {
        song.has_lyrics = false;
      } else {
        // Remember locally that this song has plain-only lyrics; the main
        // candidate finder will try to upgrade it to timed lyrics over the network.
        song._plainOnly = true;
      }
    }
    return null;
  }
  alignState.nextPromise = findLocalTimed().catch((err) => {
    console.warn('Could not prefetch next align candidate', err);
    return null;
  });
}

async function loadNextAlignCandidate(previousId) {
  const epoch = alignState.loadEpoch || 0;
  const previous = previousId || (alignState.candidate ? alignState.candidate.song.id : null);
  let candidate = null;
  const pending = alignState.nextPromise;
  alignState.nextPromise = null;
  if (pending) {
    try {
      candidate = await pending;
    } catch (err) {
      candidate = null;
    }
  }
  if (alignState.loadEpoch !== epoch) return;
  if (candidate) {
    const id = candidate.song.id;
    if (
      id === previous ||
      !isAlignEligible(candidate.song) ||
      !candidate.lyrics ||
      !candidate.synced ||
      !candidate.lines.length ||
      alignState.review.approved[id] ||
      alignState.review.rejected[id]
    ) {
      candidate = null;
    }
  }
  if (!candidate) {
    candidate = await findTimedCandidate(previous ? [previous] : [], { updateStatus: true });
  }
  if (alignState.loadEpoch !== epoch) return;
  if (!candidate) {
    showAlignCaughtUp();
    return;
  }
  applyAlignCandidate(candidate);
  prefetchAlignNext();
}

function updateAlignSongHeader(candidate) {
  const song = candidate.song;
  const wrap = $('#align-cover-wrap');
  if (wrap) wrap.innerHTML = coverMarkup(song.cover_url, 'align-cover', '♪');
  $('#align-song-title').textContent = song.title || 'Untitled';
  $('#align-song-artist').textContent = song.artists || 'Unknown artist';
  const subParts = [];
  if (song.playlist_name) subParts.push(song.playlist_name);
  if (song.album) subParts.push(song.album);
  if (song.lyrics_source) subParts.push(lyricSourceLabel(song.lyrics_source));
  $('#align-song-sub').textContent = subParts.join(' · ');
}

function renderAlignLyrics() {
  const display = $('#align-lyrics-display');
  if (!display) return;
  const candidate = alignState.candidate;
  if (!candidate) {
    display.innerHTML = '<div class="lyrics-empty muted">Loading alignment queue…</div>';
    alignState.lineEls = [];
    return;
  }
  if (!candidate.lyrics) {
    display.innerHTML = `<div class="lyrics-empty muted">No lyrics found for this track.${candidate.error ? `<br><span class="diag-missing">${esc(candidate.error)}</span>` : ''}<br>Use Retry lyrics fetch, or reject it with reason “No lyrics”.</div>`;
    alignState.lineEls = [];
    return;
  }
  if (alignState.synced && alignState.lines.length) {
    display.innerHTML = alignState.lines
      .map((line, idx) => `
        <div class="lrc-line" data-align-line-index="${idx}">
          <span class="line-ts">${formatLrcTimestamp(line.timeMs)}</span>${esc(line.text)}
        </div>`)
      .join('');
    alignState.lineEls = $$('.lrc-line', display);
    alignState.currentLineIndex = -1;
    updateAlignLyricsHighlight(true);
  } else {
    display.innerHTML = `<div class="lyrics-plain">${esc(candidate.lyrics)}</div>`;
    alignState.lineEls = [];
  }
}

function applyAlignCandidate(candidate, options = {}) {
  const audio = alignState.audio;
  const autoplay = options.autoplay !== false;
  alignState.loadEpoch = (alignState.loadEpoch || 0) + 1;
  alignState.candidate = candidate;
  alignState.offsetMs = options.offsetOverride !== undefined
    ? Math.max(-ALIGN_MAX_OFFSET_MS, Math.min(ALIGN_MAX_OFFSET_MS, Math.round(Number(options.offsetOverride) || 0)))
    : Number(candidate.offset_ms || 0);
  alignState.lines = candidate.lines || [];
  alignState.synced = !!(candidate.synced && alignState.lines.length > 0);
  alignState.currentLineIndex = -1;
  alignState.lyricsText = candidate.lyrics || null;
  recomputeAlignLoop();
  updateAlignOffsetDisplay();
  updateAlignSongHeader(candidate);
  renderAlignLyrics();
  const retryBtn = $('#align-retry-lyrics-btn');
  if (retryBtn) retryBtn.classList.toggle('hidden', !!(candidate.lyrics && alignState.synced));
  const statusEl = $('#align-lyrics-status');
  if (statusEl) {
    if (!candidate.lyrics) {
      statusEl.textContent = candidate.error ? `Lyrics error: ${candidate.error}` : 'No lyrics found';
    } else if (alignState.synced) {
      statusEl.textContent = `${lyricSourceLabel(candidate.source)} · ${alignState.lines.length} timed lines${candidate.edited ? ' · edited' : ''}`;
    } else {
      statusEl.textContent = `${lyricSourceLabel(candidate.source)} · plain text (no timestamps)`;
    }
  }
  if (!candidate.lyrics) {
    setAlignStatusMessage('No timed lyrics — reject this song or retry the fetch.');
  } else if (!alignState.synced) {
    setAlignStatusMessage('Lyrics have no timestamps — reject it or retry lyrics fetch.');
  } else {
    const firstMs = Math.max(0, alignState.lines[0].timeMs + alignState.offsetMs);
    setAlignStatusMessage(`Started at first lyric · ${formatLrcTimestamp(firstMs)}`);
  }
  updateAlignButtons();
  renderAlignStats();
  if (audio) {
    audio.pause();
    audio.src = `/api/stream/${encodeURIComponent(candidate.song.id)}`;
    audio.load();
  }
  const defaultStartMs = alignState.synced ? Math.max(0, alignState.lines[0].timeMs + alignState.offsetMs) : 0;
  const startMs = options.startMsOverride !== undefined
    ? Math.max(0, Math.round(Number(options.startMsOverride) || 0))
    : defaultStartMs;
  startAlignPlaybackAt(startMs, autoplay);
  updateAlignLoopButton();
}

function enterAlignView() {
  if (!alignState.loadedOnce) {
    loadAlignSongs({ silent: false });
    return;
  }
  renderAlignStats();
  loadAlignSongs({ silent: true });
  if (!alignState.candidate && !alignState.busy) {
    const eligible = alignEligibleSongs();
    if (eligible.length) loadNextAlignCandidate(null);
  }
}

function leaveAlignView() {
  if (alignState.audio && !alignState.audio.paused) {
    alignState.audio.pause();
  }
}

function updateAlignTimeAndSeek() {
  const audio = alignState.audio;
  if (!audio) return;
  const duration = isFinite(audio.duration) && audio.duration > 0
    ? audio.duration
    : alignState.candidate && alignState.candidate.song && alignState.candidate.song.duration_ms
      ? Number(alignState.candidate.song.duration_ms) / 1000
      : 0;
  const current = isFinite(audio.currentTime) ? audio.currentTime : 0;
  if (!alignState.seeking) {
    const seek = $('#align-seek');
    if (seek) seek.value = duration > 0 ? String(Math.round((current / duration) * 1000)) : '0';
  }
  const timeEl = $('#align-time');
  if (timeEl) timeEl.textContent = fmtTime(current);
  const durEl = $('#align-duration');
  if (durEl) durEl.textContent = fmtTime(duration);
}

function updateAlignLyricsHighlight(forceScroll = false) {
  if (!alignState.synced || !alignState.lines.length) return;
  const audio = alignState.audio;
  if (!audio) return;
  const currentMs = (audio.currentTime || 0) * 1000;
  const offset = Number(alignState.offsetMs || 0);
  let active = -1;
  let lo = 0;
  let hi = alignState.lines.length - 1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (alignState.lines[mid].timeMs + offset <= currentMs + 40) {
      active = mid;
      lo = mid + 1;
    } else {
      hi = mid - 1;
    }
  }
  if (active === alignState.currentLineIndex && !forceScroll) return;
  alignState.currentLineIndex = active;
  const lineEls = alignState.lineEls;
  for (let i = 0; i < lineEls.length; i += 1) {
    lineEls[i].classList.toggle('current', i === active);
    lineEls[i].classList.toggle('past', i < active);
  }
  if (active >= 0 && state.view === 'align') {
    const display = $('#align-lyrics-display');
    const el = lineEls[active];
    if (display && el) {
      const top = el.offsetTop - display.clientHeight / 2 + el.clientHeight / 2;
      try {
        display.scrollTo({ top: Math.max(0, top), behavior: forceScroll ? 'auto' : 'smooth' });
      } catch (_) {
        display.scrollTop = Math.max(0, top);
      }
    }
  }
}

function startAlignPlaybackAt(ms, autoplay = true) {
  const audio = alignState.audio;
  if (!audio) return;
  alignState.loadToken = (alignState.loadToken || 0) + 1;
  const token = alignState.loadToken;
  const targetSec = Math.max(0, Number(ms || 0) / 1000);
  let started = false;
  const begin = () => {
    if (started || token !== alignState.loadToken) return;
    started = true;
    try {
      audio.currentTime = targetSec;
    } catch (_) {}
    updateAlignTimeAndSeek();
    updateAlignLyricsHighlight(true);
    if (autoplay) {
      const promise = audio.play();
      if (promise && promise.catch) {
        promise.catch((err) => {
          if (err && err.name !== 'AbortError') {
            setAlignStatusMessage('Press Space or Play to start audio.');
          }
        });
      }
    }
  };
  if (audio.readyState >= 1) {
    begin();
  } else {
    const onMeta = () => {
      audio.removeEventListener('loadedmetadata', onMeta);
      begin();
    };
    audio.addEventListener('loadedmetadata', onMeta);
    window.setTimeout(() => {
      if (!started && token === alignState.loadToken && audio.readyState >= 1) begin();
    }, 500);
  }
}

function toggleAlignPlay() {
  const audio = alignState.audio;
  if (!audio || !alignState.candidate) return;
  if (audio.paused) {
    const p = audio.play();
    if (p && p.catch) p.catch((err) => {
      if (err && err.name !== 'AbortError') setAlignStatusMessage('Press Space or Play to start audio.');
    });
  } else {
    audio.pause();
  }
  updateAlignButtons();
}

function seekAlignToMs(ms, autoplay = false) {
  const audio = alignState.audio;
  if (!audio) return;
  const duration = isFinite(audio.duration) && audio.duration > 0 ? audio.duration : null;
  let seconds = Math.max(0, Number(ms || 0) / 1000);
  if (duration !== null) seconds = Math.min(duration, seconds);
  try {
    audio.currentTime = seconds;
  } catch (_) {}
  updateAlignTimeAndSeek();
  updateAlignLyricsHighlight(true);
  if (autoplay && audio.paused) {
    const p = audio.play();
    if (p && p.catch) p.catch(() => {});
  }
  updateAlignButtons();
}

function replayAlignFromFirstLyric() {
  if (!alignState.synced || !alignState.lines.length) {
    seekAlignToMs(0, true);
    return;
  }
  const target = Math.max(0, alignState.lines[0].timeMs + Number(alignState.offsetMs || 0));
  seekAlignToMs(target, true);
}

function seekAlignBy(deltaSeconds) {
  const audio = alignState.audio;
  if (!audio) return;
  const duration = isFinite(audio.duration) && audio.duration > 0 ? audio.duration : 0;
  let target = (audio.currentTime || 0) + deltaSeconds;
  if (duration) target = Math.min(duration, target);
  target = Math.max(0, target);
  try {
    audio.currentTime = target;
  } catch (_) {}
  updateAlignTimeAndSeek();
  updateAlignLyricsHighlight(true);
}

function toggleAlignLoop() {
  if (!alignState.synced || !alignState.lines.length) {
    setAlignStatusMessage('Loop needs timed lyrics.');
    return;
  }
  alignState.loopEnabled = !alignState.loopEnabled;
  recomputeAlignLoop();
  if (alignState.loopEnabled) {
    seekAlignToMs(alignState.loopStartMs, true);
    setAlignStatusMessage(`Looping first lines (${(alignState.loopStartMs / 1000).toFixed(2)}s – ${(alignState.loopEndMs / 1000).toFixed(2)}s).`);
  } else {
    setAlignStatusMessage('Loop off.');
  }
}

function setAlignOffsetValue(value) {
  if (!alignState.candidate) return;
  const parsed = Math.round(Number(value) || 0);
  alignState.offsetMs = Math.max(-ALIGN_MAX_OFFSET_MS, Math.min(ALIGN_MAX_OFFSET_MS, parsed));
  updateAlignOffsetDisplay();
  recomputeAlignLoop();
  updateAlignLyricsHighlight(true);
}

function adjustAlignOffset(delta) {
  if (!alignState.candidate) return;
  setAlignOffsetValue(Number(alignState.offsetMs || 0) + Number(delta || 0));
}

async function runRigidAlign() {
  if (alignState.busy || !alignState.candidate) return;
  if (!alignState.synced || !alignState.lines.length) {
    toast('No timed lyrics to align.', 'error');
    return;
  }
  const candidate = alignState.candidate;
  const songId = candidate.song.id;
  const lines = alignState.lines.map((line) => ({ time_ms: line.timeMs, text: line.text }));
  const btn = $('#align-rigid-btn');
  alignState.busy = true;
  updateAlignButtons();
  if (btn) btn.textContent = 'Aligning…';
  setAlignStatusMessage('Running rigid aligner model…');
  try {
    const result = await api(`/api/songs/${encodeURIComponent(songId)}/rigid-align`, {
      method: 'POST',
      body: { lines: lines },
    });
    if (!alignState.candidate || alignState.candidate.song.id !== songId) return;
    const shiftMs = Math.round(Number(result.shift_ms) || 0);
    setAlignOffsetValue(shiftMs);
    const confidence = result.confidence || {};
    const score = confidence.score !== undefined ? confidence.score : '?';
    const level = confidence.level || 'unknown';
    const review = confidence.review_recommended ? ' · ⚠ review recommended' : '';
    setAlignStatusMessage(
      `Rigid Align: shift ${shiftMs >= 0 ? '+' : ''}${shiftMs} ms · first line at ${Number(result.placement_s || 0).toFixed(3)}s · confidence ${score}/100 (${level})${review}`
    );
    if (confidence.review_recommended) {
      toast(`Rigid align confidence is ${level} (${score}/100) — review recommended.`, 'info', 2600);
    }
  } catch (err) {
    showError(err);
    setAlignStatusMessage('Rigid align failed: ' + (err.message || err));
  } finally {
    alignState.busy = false;
    if (btn) btn.textContent = '⚡ Rigid Align';
    updateAlignButtons();
    renderAlignStats();
  }
}

async function approveAlignCurrent() {
  if (alignState.busy || !alignState.candidate) return;
  if (!alignState.synced || !alignState.lines.length) {
    toast('This song has no timed lyrics to approve. Reject it or retry lyrics fetch.', 'error');
    return;
  }
  const candidate = alignState.candidate;
  const songId = candidate.song.id;
  const offsetApplied = Math.round(Number(alignState.offsetMs || 0));
  alignState.busy = true;
  updateAlignButtons();
  if (alignState.audio) alignState.audio.pause();
  setAlignStatusMessage('Saving approved lyrics…');
  try {
    const shifted = alignState.lines.map((line) => ({
      timeMs: Math.max(0, line.timeMs + offsetApplied),
      text: line.text,
    }));
    const finalLrc = toLrcString(shifted);
    const data = await api(`/api/songs/${encodeURIComponent(songId)}/lyrics`, {
      method: 'PUT',
      body: { lyrics: finalLrc, offset_ms: 0, edited: true },
    });
    alignState.review.approved[songId] = {
      approvedAt: Date.now(),
      offsetApplied: offsetApplied,
      title: candidate.song.title || '',
      artists: candidate.song.artists || '',
    };
    delete alignState.review.rejected[songId];
    saveAlignReview();
    const songRec = alignState.songs.find((song) => song.id === songId);
    if (songRec) {
      songRec.has_lyrics = true;
      songRec.lyrics_edited = true;
      songRec.lyrics_source = data.lyrics_source || songRec.lyrics_source;
      songRec.lyrics_offset_ms = 0;
    }
    renderAlignStats();
    await loadNextAlignCandidate(songId);
  } catch (err) {
    showError(err);
    setAlignStatusMessage('Approve failed: ' + (err.message || err));
  } finally {
    alignState.busy = false;
    updateAlignButtons();
    renderAlignStats();
  }
}

async function rejectAlignCurrent(reasonOverride) {
  if (alignState.busy || !alignState.candidate) return;
  const candidate = alignState.candidate;
  const songId = candidate.song.id;
  const select = $('#align-reject-reason');
  const reason = reasonOverride || (select ? select.value : 'other');
  alignState.busy = true;
  updateAlignButtons();
  if (alignState.audio) alignState.audio.pause();
  alignState.review.rejected[songId] = {
    rejectedAt: Date.now(),
    reason: reason,
    title: candidate.song.title || '',
    artists: candidate.song.artists || '',
  };
  delete alignState.review.approved[songId];
  saveAlignReview();
  renderAlignStats();
  setAlignStatusMessage(`Rejected (${reason}) — loading next song…`);
  try {
    await loadNextAlignCandidate(songId);
  } catch (err) {
    showError(err);
  } finally {
    alignState.busy = false;
    updateAlignButtons();
    renderAlignStats();
  }
}

async function retryAlignLyrics() {
  if (alignState.busy || !alignState.candidate) return;
  const song = alignState.candidate.song;
  alignState.busy = true;
  updateAlignButtons();
  if (alignState.audio) alignState.audio.pause();
  setAlignStatusMessage('Retrying lyrics fetch…');
  try {
    const updated = await loadAlignCandidateData(song, { quiet: false, forceFetch: true });
    if (updated.lyrics && updated.synced && updated.lines.length > 0) {
      applyAlignCandidate(updated);
      prefetchAlignNext();
    } else {
      toast('No timed lyrics found for this song.', 'error');
      setAlignStatusMessage('Still no timed lyrics for this song.');
    }
  } catch (err) {
    showError(err);
  } finally {
    alignState.busy = false;
    updateAlignButtons();
    renderAlignStats();
  }
}

async function fetchMissingAlignLyrics() {
  if (alignState.batchRunning) return;
  const missing = alignState.songs.filter((song) => song.downloaded && !song.has_lyrics);
  if (!missing.length) {
    toast('All downloaded songs already have lyrics.', 'success');
    return;
  }
  alignState.batchRunning = true;
  alignState.batchCancel = false;
  renderAlignStats();
  const total = missing.length;
  let nextIndex = 0;
  let done = 0;
  let found = 0;
  setAlignStatusMessage(`Fetching missing lyrics 0/${total}…`);
  async function worker() {
    while (nextIndex < total && !alignState.batchCancel) {
      const idx = nextIndex;
      nextIndex += 1;
      const song = missing[idx];
      try {
        const res = await api(`/api/songs/${encodeURIComponent(song.id)}/lyrics/fetch`, {
          method: 'POST',
          body: { provider: 'auto' },
        });
        if (res && res.found) {
          song.has_lyrics = true;
          song.lyrics_source = res.lyrics_source;
          found += 1;
        }
      } catch (_) {}
      done += 1;
      if (done % 3 === 0 || done === total) {
        alignState.stats.missing_lyrics = alignState.songs.filter((item) => !item.has_lyrics).length;
        renderAlignStats();
        setAlignStatusMessage(`Fetching missing lyrics ${done}/${total} · found ${found}…`);
      }
    }
  }
  try {
    await Promise.all([worker(), worker()]);
  } finally {
    alignState.batchRunning = false;
    alignState.stats.missing_lyrics = alignState.songs.filter((item) => !item.has_lyrics).length;
    renderAlignStats();
    setAlignStatusMessage(`Lyrics fetch finished: ${found}/${total} found.`);
    toast(`Lyrics fetched: ${found}/${total} found.`, 'success');
  }
}

async function exportAlignDataset() {
  if (alignState.exporting) return;
  const ids = Object.keys(alignState.review.approved);
  if (!ids.length) {
    toast('No approved songs yet.', 'error');
    return;
  }
  ids.sort((a, b) => (alignState.review.approved[a].approvedAt || 0) - (alignState.review.approved[b].approvedAt || 0));
  alignState.exporting = true;
  renderAlignStats();
  setAlignStatusMessage(`Preparing dataset for ${ids.length} approved songs…`);
  try {
    const records = new Array(ids.length);
    let nextIndex = 0;
    let done = 0;
    async function worker() {
      while (nextIndex < ids.length) {
        const idx = nextIndex;
        nextIndex += 1;
        const songId = ids[idx];
        const review = alignState.review.approved[songId] || {};
        const songRec = alignState.songs.find((song) => song.id === songId) || null;
        let lyricsPayload = null;
        let songDetail = null;
        try {
          lyricsPayload = await api(`/api/songs/${encodeURIComponent(songId)}/lyrics`);
        } catch (_) {}
        if (!songRec || !songRec.file_path || !songRec.playlist_name) {
          try {
            songDetail = await api(`/api/songs/${encodeURIComponent(songId)}`);
          } catch (_) {}
        }
        const meta = songRec || songDetail || {};
        const lyrics = (lyricsPayload && lyricsPayload.lyrics) || '';
        const parsed = parseLrc(lyrics);
        records[idx] = {
          song_id: songId,
          playlist_id: meta.playlist_id || (songDetail && songDetail.playlist_id) || null,
          playlist_name: meta.playlist_name || (songDetail && songDetail.playlist_name) || '',
          title: meta.title || (songDetail && songDetail.title) || review.title || '',
          artists: meta.artists || (songDetail && songDetail.artists) || review.artists || '',
          album: meta.album || (songDetail && songDetail.album) || '',
          duration_ms: Number(meta.duration_ms || (songDetail && songDetail.duration_ms) || 0),
          audio_path: meta.file_path || (songDetail && songDetail.file_path) || null,
          lyrics_source: lyricsPayload ? lyricsPayload.lyrics_source : null,
          lyrics_edited: lyricsPayload ? !!lyricsPayload.lyrics_edited : false,
          approved_at: review.approvedAt || null,
          approved_offset_ms: review.offsetApplied || 0,
          lyrics: lyrics,
          lines: parsed.lines.map((line) => ({ time_ms: line.timeMs, text: line.text })),
        };
        done += 1;
        if (done % 10 === 0 || done === ids.length) {
          setAlignStatusMessage(`Preparing dataset ${done}/${ids.length}…`);
        }
      }
    }
    await Promise.all([worker(), worker(), worker(), worker()]);
    const jsonl = records.map((record) => JSON.stringify(record)).join('\n') + '\n';
    const blob = new Blob([jsonl], { type: 'application/x-ndjson;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    const stamp = new Date().toISOString().slice(0, 10);
    link.href = url;
    link.download = `ghostify-lyrics-dataset-${stamp}.jsonl`;
    document.body.appendChild(link);
    link.click();
    link.remove();
    window.setTimeout(() => URL.revokeObjectURL(url), 5000);
    setAlignStatusMessage(`Exported ${ids.length} approved songs.`);
    toast(`Dataset exported (${ids.length} songs).`, 'success');
  } catch (err) {
    showError(err);
    setAlignStatusMessage('Dataset export failed: ' + (err.message || err));
  } finally {
    alignState.exporting = false;
    renderAlignStats();
  }
}

function exportAlignSession() {
  if (alignState.exporting) return;
  const lines = [];
  lines.push(
    JSON.stringify({
      type: 'align_session',
      version: 1,
      exported_at: Date.now(),
      app: 'ghostify-web-ui',
    })
  );
  const approved = alignState.review.approved || {};
  for (const [songId, info] of Object.entries(approved)) {
    lines.push(
      JSON.stringify({
        type: 'approved',
        song_id: songId,
        approved_at: info.approvedAt || null,
        approvedAt: info.approvedAt || null,
        offset_applied_ms: info.offsetApplied || 0,
        offsetApplied: info.offsetApplied || 0,
        title: info.title || '',
        artists: info.artists || '',
      })
    );
  }
  const rejected = alignState.review.rejected || {};
  for (const [songId, info] of Object.entries(rejected)) {
    lines.push(
      JSON.stringify({
        type: 'rejected',
        song_id: songId,
        rejected_at: info.rejectedAt || null,
        rejectedAt: info.rejectedAt || null,
        reason: info.reason || 'other',
        title: info.title || '',
        artists: info.artists || '',
        auto: !!info.auto,
      })
    );
  }
  const candidate = alignState.candidate;
  if (candidate && candidate.song && !approved[candidate.song.id] && !rejected[candidate.song.id]) {
    const audio = alignState.audio;
    const currentSec = audio && isFinite(audio.currentTime) && audio.currentTime > 0 ? audio.currentTime : 0;
    lines.push(
      JSON.stringify({
        type: 'current',
        song_id: candidate.song.id,
        playlist_id: candidate.song.playlist_id || null,
        title: candidate.song.title || '',
        artists: candidate.song.artists || '',
        offset_ms: Number(alignState.offsetMs || 0),
        current_time_ms: Math.round(currentSec * 1000),
        paused: !audio || audio.paused,
        loop_enabled: !!alignState.loopEnabled,
        loop_start_ms: alignState.loopStartMs,
        loop_end_ms: alignState.loopEndMs,
      })
    );
  }
  const blob = new Blob([lines.join('\n') + '\n'], { type: 'application/x-ndjson;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  const stamp = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
  link.href = url;
  link.download = `ghostify-align-session-${stamp}.jsonl`;
  document.body.appendChild(link);
  link.click();
  link.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 5000);
  const approvedCount = Object.keys(approved).length;
  const rejectedCount = Object.keys(rejected).length;
  setAlignStatusMessage(
    `Saved session: ${approvedCount} approved, ${rejectedCount} rejected${candidate ? ', current song position included' : ''}.`
  );
  toast('Alignment session saved.', 'success', 2000);
}

async function restoreImportedSessionCurrent() {
  const record = alignState.pendingRestore;
  alignState.pendingRestore = null;
  if (!record || !record.song_id) return;
  const song = alignState.songs.find((item) => item.id === record.song_id);
  if (!song || !isAlignEligible(song)) {
    setAlignStatusMessage('Saved current song is no longer eligible — loading next song…');
    await loadNextAlignCandidate(record.song_id);
    return;
  }
  alignState.busy = true;
  updateAlignButtons();
  try {
    const candidate = await loadAlignCandidateData(song, { quiet: false });
    if (candidate.lyrics && candidate.synced && candidate.lines.length > 0) {
      const offsetOverride = Math.max(-ALIGN_MAX_OFFSET_MS, Math.min(ALIGN_MAX_OFFSET_MS, Math.round(Number(record.offset_ms) || 0)));
      const savedTimeMs = Number(record.current_time_ms || 0);
      const defaultStart = Math.max(0, candidate.lines[0].timeMs + offsetOverride);
      const startMs = savedTimeMs > 0 ? Math.round(savedTimeMs) : defaultStart;
      applyAlignCandidate(candidate, {
        offsetOverride: offsetOverride,
        startMsOverride: startMs,
        autoplay: false,
      });
      alignState.loopEnabled = !!record.loop_enabled;
      recomputeAlignLoop();
      updateAlignLoopButton();
      setAlignStatusMessage(`Session restored at ${formatLrcTimestamp(startMs)} (paused) — press Space to play.`);
      prefetchAlignNext();
    } else {
      if (candidate.error) alignState.sessionSkipped.add(song.id);
      else markAlignAutoSkipped(song, 'no_timed_lyrics');
      setAlignStatusMessage('Saved current song has no timed lyrics anymore — loading next song…');
      await loadNextAlignCandidate(song.id);
    }
  } catch (err) {
    showError(err);
  } finally {
    alignState.busy = false;
    updateAlignButtons();
    renderAlignStats();
  }
}

async function importAlignSessionFile(file) {
  if (!file) return;
  if (alignState.busy) {
    toast('Wait for the current action to finish before importing.', 'info');
    return;
  }
  let text = '';
  try {
    text = await file.text();
  } catch (err) {
    showError(err);
    return;
  }
  const rawLines = text
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.length > 0);
  if (!rawLines.length) {
    toast('Session file is empty.', 'error');
    return;
  }

  alignState.busy = true;
  updateAlignButtons();
  const approved = alignState.review.approved;
  const rejected = alignState.review.rejected;
  let approvedCount = 0;
  let rejectedCount = 0;
  let ignored = 0;
  let currentRecord = null;

  for (const raw of rawLines) {
    let record = null;
    try {
      record = JSON.parse(raw);
    } catch (_) {
      ignored += 1;
      continue;
    }
    if (!record || typeof record !== 'object' || Array.isArray(record)) {
      ignored += 1;
      continue;
    }
    // Support a single-object localStorage-style backup too.
    if (!record.type && !record.song_id && record.approved && typeof record.approved === 'object') {
      for (const [songId, info] of Object.entries(record.approved)) {
        approved[songId] = {
          approvedAt: Number((info && info.approvedAt) || (info && info.approved_at)) || Date.now(),
          offsetApplied: Number((info && info.offsetApplied) || (info && info.offset_applied_ms)) || 0,
          title: (info && info.title) || '',
          artists: (info && info.artists) || '',
        };
        delete rejected[songId];
        approvedCount += 1;
      }
      if (record.rejected && typeof record.rejected === 'object') {
        for (const [songId, info] of Object.entries(record.rejected)) {
          rejected[songId] = {
            rejectedAt: Number((info && info.rejectedAt) || (info && info.rejected_at)) || Date.now(),
            reason: (info && info.reason) || 'other',
            title: (info && info.title) || '',
            artists: (info && info.artists) || '',
            auto: !!(info && info.auto),
          };
          delete approved[songId];
          rejectedCount += 1;
        }
      }
      continue;
    }
    const type = record.type;
    if (type === 'align_session' || type === 'session') continue;
    if (type === 'current') {
      currentRecord = record;
      continue;
    }
    const songId = record.song_id || record.songId || record.id;
    if (!songId) {
      ignored += 1;
      continue;
    }
    if (type === 'approved' || (!type && Array.isArray(record.lines))) {
      // Session approved record or dataset JSONL record.
      const approvedAt = Number(record.approved_at || record.approvedAt) || Date.now();
      let offsetApplied = 0;
      if (record.offset_applied_ms !== undefined) offsetApplied = Number(record.offset_applied_ms) || 0;
      else if (record.approved_offset_ms !== undefined) offsetApplied = Number(record.approved_offset_ms) || 0;
      else if (record.offsetApplied !== undefined) offsetApplied = Number(record.offsetApplied) || 0;
      approved[songId] = {
        approvedAt: approvedAt,
        offsetApplied: offsetApplied,
        title: record.title || '',
        artists: record.artists || '',
      };
      delete rejected[songId];
      approvedCount += 1;
    } else if (type === 'rejected') {
      rejected[songId] = {
        rejectedAt: Number(record.rejected_at || record.rejectedAt) || Date.now(),
        reason: record.reason || 'other',
        title: record.title || '',
        artists: record.artists || '',
        auto: !!record.auto,
      };
      delete approved[songId];
      rejectedCount += 1;
    } else {
      ignored += 1;
    }
  }

  saveAlignReview();
  renderAlignStats();
  alignState.pendingRestore = currentRecord;
  toast(
    `Imported session: ${approvedCount} approved, ${rejectedCount} rejected${ignored ? `, ${ignored} ignored` : ''}.`,
    'success',
    3200
  );

  if (state.view === 'align') {
    if (currentRecord) {
      await restoreImportedSessionCurrent();
    } else if (
      alignState.candidate &&
      (approved[alignState.candidate.song.id] || rejected[alignState.candidate.song.id])
    ) {
      const oldId = alignState.candidate.song.id;
      await loadNextAlignCandidate(oldId);
    } else if (!alignState.candidate) {
      const eligible = alignEligibleSongs();
      if (eligible.length) await loadNextAlignCandidate(null);
      else showAlignCaughtUp();
    }
  }
  alignState.busy = false;
  updateAlignButtons();
  renderAlignStats();
}

function resetAlignRejected() {
  const ids = Object.keys(alignState.review.rejected);
  if (!ids.length) return;
  if (!window.confirm(`Re-enable ${ids.length} rejected song${ids.length === 1 ? '' : 's'} for review?`)) return;
  alignState.review.rejected = {};
  alignState.sessionSkipped.clear();
  alignState.songs.forEach((song) => { song._plainOnly = false; });
  saveAlignReview();
  renderAlignStats();
  setAlignStatusMessage(`Re-enabled ${ids.length} rejected songs.`);
  if (state.view === 'align' && !alignState.busy) {
    if (!alignState.candidate) {
      const eligible = alignEligibleSongs();
      if (eligible.length) loadNextAlignCandidate(null);
    } else {
      prefetchAlignNext();
    }
  }
}

function initAlignFeature() {
  alignState.audio = document.getElementById('align-audio');
  loadAlignReview();
  try {
    const savedReason = window.localStorage.getItem(ALIGN_REASON_KEY);
    const reasonSelect = $('#align-reject-reason');
    if (savedReason && reasonSelect) reasonSelect.value = savedReason;
  } catch (_) {}
  const reasonSelect = $('#align-reject-reason');
  if (reasonSelect) {
    reasonSelect.addEventListener('change', () => {
      try {
        window.localStorage.setItem(ALIGN_REASON_KEY, reasonSelect.value);
      } catch (_) {}
    });
  }

  const audio = alignState.audio;
  if (audio) {
    audio.addEventListener('play', () => {
      updateAlignButtons();
      if (player.audio && !player.audio.paused) player.audio.pause();
    });
    audio.addEventListener('pause', updateAlignButtons);
    audio.addEventListener('timeupdate', () => {
      if (alignState.loopEnabled && alignState.loopEndMs > alignState.loopStartMs) {
        if ((audio.currentTime || 0) >= alignState.loopEndMs / 1000) {
          try {
            audio.currentTime = alignState.loopStartMs / 1000;
          } catch (_) {}
        }
      }
      updateAlignTimeAndSeek();
      updateAlignLyricsHighlight();
    });
    audio.addEventListener('loadedmetadata', updateAlignTimeAndSeek);
    audio.addEventListener('durationchange', updateAlignTimeAndSeek);
    audio.addEventListener('ended', () => {
      if (alignState.loopEnabled && alignState.loopEndMs > alignState.loopStartMs) {
        seekAlignToMs(alignState.loopStartMs, true);
      } else {
        updateAlignButtons();
      }
    });
    audio.addEventListener('error', () => {
      if (alignState.candidate) {
        setAlignStatusMessage('Playback error: audio file may be missing or unreadable.');
        updateAlignButtons();
      }
    });
  }
  if (player.audio) {
    player.audio.addEventListener('play', () => {
      if (alignState.audio && !alignState.audio.paused) alignState.audio.pause();
    });
  }

  const seek = $('#align-seek');
  if (seek) {
    seek.addEventListener('input', () => {
      alignState.seeking = true;
      const dur = isFinite(audio.duration) && audio.duration > 0 ? audio.duration : 0;
      const preview = dur * (Number(seek.value) / 1000);
      const timeEl = $('#align-time');
      if (timeEl) timeEl.textContent = fmtTime(preview);
    });
    seek.addEventListener('change', () => {
      alignState.seeking = false;
      const dur = isFinite(audio.duration) && audio.duration > 0 ? audio.duration : 0;
      if (dur > 0) {
        try {
          audio.currentTime = dur * (Number(seek.value) / 1000);
        } catch (_) {}
      }
      updateAlignTimeAndSeek();
      updateAlignLyricsHighlight(true);
    });
  }

  $('#align-play-btn').addEventListener('click', toggleAlignPlay);
  const offsetInput = $('#align-offset-value');
  if (offsetInput && String(offsetInput.tagName || '').toLowerCase() === 'input') {
    offsetInput.addEventListener('change', () => {
      const parsed = Number(offsetInput.value);
      if (!isFinite(parsed)) {
        updateAlignOffsetDisplay();
        return;
      }
      setAlignOffsetValue(parsed);
    });
    offsetInput.addEventListener('keydown', (event) => {
      if (event.key === 'Enter') {
        event.preventDefault();
        offsetInput.blur();
      }
    });
  }
  $('#align-replay-btn').addEventListener('click', replayAlignFromFirstLyric);
  $('#align-back-btn').addEventListener('click', () => seekAlignBy(-5));
  $('#align-fwd-btn').addEventListener('click', () => seekAlignBy(5));
  $('#align-loop-btn').addEventListener('click', toggleAlignLoop);
  $('#align-rigid-btn').addEventListener('click', runRigidAlign);
  $('#align-approve-btn').addEventListener('click', approveAlignCurrent);
  $('#align-reject-btn').addEventListener('click', () => rejectAlignCurrent());
  $('#align-retry-lyrics-btn').addEventListener('click', retryAlignLyrics);
  $('#align-refresh-btn').addEventListener('click', () => loadAlignSongs({ silent: false }));
  $('#align-fetch-missing-btn').addEventListener('click', fetchMissingAlignLyrics);
  $('#align-export-btn').addEventListener('click', exportAlignDataset);
  $('#align-session-export-btn').addEventListener('click', exportAlignSession);
  $('#align-session-import-btn').addEventListener('click', () => {
    const input = $('#align-session-import-input');
    if (!input) return;
    input.value = '';
    input.click();
  });
  $('#align-session-import-input').addEventListener('change', (event) => {
    const input = event.target;
    const file = input && input.files && input.files[0];
    if (file) {
      importAlignSessionFile(file);
    }
    if (input) input.value = '';
  });
  $('#align-reset-rejected-btn').addEventListener('click', resetAlignRejected);

  $('.align-offset-buttons').addEventListener('click', (event) => {
    const resetBtn = event.target.closest('[data-align-offset-reset]');
    if (resetBtn) {
      setAlignOffsetValue(0);
      return;
    }
    const btn = event.target.closest('[data-align-offset]');
    if (btn) adjustAlignOffset(Number(btn.dataset.alignOffset));
  });

  $('#align-lyrics-display').addEventListener('click', (event) => {
    const lineEl = event.target.closest('[data-align-line-index]');
    if (!lineEl) return;
    const idx = Number(lineEl.dataset.alignLineIndex);
    const line = alignState.lines[idx];
    if (!line) return;
    seekAlignToMs(Math.max(0, line.timeMs + Number(alignState.offsetMs || 0)), true);
  });

  document.addEventListener('keydown', (event) => {
    if (state.view !== 'align') return;
    const asrModal = document.getElementById('asr-modal');
    if (asrModal && !asrModal.classList.contains('hidden')) return;
    if (isTypingTarget(event.target)) return;
    if (event.ctrlKey || event.metaKey || event.altKey) return;
    const key = event.key;
    if (event.code === 'Space') {
      event.preventDefault();
      toggleAlignPlay();
      return;
    }
    if (key === 'ArrowLeft') {
      event.preventDefault();
      seekAlignBy(event.shiftKey ? -10 : -2);
      return;
    }
    if (key === 'ArrowRight') {
      event.preventDefault();
      seekAlignBy(event.shiftKey ? 10 : 2);
      return;
    }
    if (key === '[' || key === ']') {
      event.preventDefault();
      adjustAlignOffset((key === ']' ? 1 : -1) * (event.shiftKey ? 10 : 50));
      return;
    }
    if (key === ',' || key === '.') {
      event.preventDefault();
      adjustAlignOffset(key === '.' ? 10 : -10);
      return;
    }
    if (key === 'l' || key === 'L') {
      event.preventDefault();
      toggleAlignLoop();
      return;
    }
    if (key === 'g' || key === 'G') {
      event.preventDefault();
      runRigidAlign();
      return;
    }
    if (key === 's' || key === 'S') {
      event.preventDefault();
      replayAlignFromFirstLyric();
      return;
    }
    if (key === 'a' || key === 'A' || key === 'Enter') {
      event.preventDefault();
      approveAlignCurrent();
      return;
    }
    if (key === 'r' || key === 'R' || key === 'Backspace') {
      event.preventDefault();
      rejectAlignCurrent();
      return;
    }
  });

  alignState.refreshTimer = window.setInterval(() => {
    if (
      state.view === 'align' &&
      alignState.loadedOnce &&
      !alignState.loading &&
      !alignState.busy &&
      !alignState.batchRunning &&
      !document.hidden &&
      alignState.stats.downloading > 0
    ) {
      loadAlignSongs({ silent: true });
    }
  }, 20000);

  renderAlignStats();
  updateAlignOffsetDisplay();
  updateAlignLoopButton();
  updateAlignButtons();
}

// ---------------------------------------------------------------------------
// AI lyric timing (GPU generation + inspector)
// ---------------------------------------------------------------------------

const ASR_LANG_KEY = 'ghostify.asr.lang.v1';
const ASR_TAB_KEY = 'ghostify.asr.tab.v1';

const asrState = {
  status: null,
  busy: false,
  modalSongId: null,
  modalData: null,
  modalLoading: false,
  modalTerminal: false,
  modalLrcDirty: false,
  modalAudioSongId: null,
  autoInspectSongId: null,
  pollBusy: false,
  saving: false,
  savingModel: null,
  compareTabs: {},
  compareLrcDirty: {},
  compareLrcValues: {},
};

function getAsrLanguage() {
  const sel = $('#asr-language');
  const value = (sel && sel.value) || 'auto';
  try { window.localStorage.setItem(ASR_LANG_KEY, value); } catch (_) {}
  return value;
}

function asrSummaryText() {
  const status = asrState.status;
  if (!status) {
    return {
      text: 'Idle — no generation queued.',
      percent: 0,
      paused: false,
      counts: { pending: 0, running: 0, done: 0, error: 0, total: 0 },
      active: null,
    };
  }
  const counts = status.counts || { pending: 0, running: 0, done: 0, error: 0, total: 0 };
  const active = status.active || null;
  const total = Number(counts.total || 0);
  const finished = Number(counts.done || 0) + Number(counts.error || 0);
  const errorBit = counts.error
    ? ` · ${counts.error} error${counts.error === 1 ? '' : 's'}`
    : '';
  const pendingBit = counts.pending ? ` · ${counts.pending} queued` : '';
  let percent = total > 0 ? Math.round((finished / total) * 100) : 0;
  let text = 'Idle — no generation queued.';
  if (active) {
    const activeProgress = Number(active.progress, 10) || 0;
    percent = total > 0
      ? Math.min(100, Math.round(((finished + activeProgress / 100) / total) * 100))
      : activeProgress;
    const prefix = status.paused ? 'Pausing after current · ' : '';
    const title = active.title ? ` · ${active.title}` : '';
    const msg = active.message || active.stage || 'generating';
    text = `${prefix}${finished}/${total} done${title} · ${msg}${errorBit}${pendingBit}`;
  } else if (status.paused && counts.pending) {
    text = `Paused · ${counts.pending} queued · ${counts.done || 0} generated${errorBit}`;
  } else if (counts.pending) {
    const next = status.next && status.next.title ? ` · next: ${status.next.title}` : '';
    text = `${counts.pending} queued${next} · ${counts.done || 0} generated${errorBit}`;
  } else if (total > 0) {
    text = `${counts.done || 0} generated${errorBit} · Idle`;
  }
  return { text, percent, paused: !!status.paused, counts, active };
}

function renderAsrBar() {
  const info = asrSummaryText();
  const textEl = $('#asr-progress-text');
  if (textEl) textEl.textContent = info.text;
  const fill = $('#asr-progress-fill');
  if (fill) fill.style.width = `${Math.max(0, Math.min(100, info.percent || 0))}%`;

  const status = asrState.status;
  const hasCandidate = !!(typeof alignState !== 'undefined' && alignState && alignState.candidate);
  const currentSongId = hasCandidate ? alignState.candidate.song.id : null;
  const currentRunning = !!(status && status.active && currentSongId && status.active.song_id === currentSongId);
  const currentPending = asrState.autoInspectSongId && currentSongId && asrState.autoInspectSongId === currentSongId;

  const genCur = $('#asr-generate-current-btn');
  if (genCur) {
    genCur.disabled = !hasCandidate || asrState.busy || !!currentRunning || !!currentPending;
    genCur.textContent = currentRunning || currentPending ? 'Generating this song…' : '✨ Generate this song';
  }
  const genAll = $('#asr-generate-all-btn');
  if (genAll) {
    const downloaded = (typeof alignState !== 'undefined' && alignState && alignState.stats && alignState.stats.downloaded) || 0;
    genAll.textContent = downloaded ? `✨ Generate all downloaded (${downloaded})` : '✨ Generate all downloaded';
    genAll.disabled = !!asrState.busy;
  }
  const inspectBtn = $('#asr-inspect-btn');
  if (inspectBtn) inspectBtn.disabled = !hasCandidate;

  const pauseBtn = $('#asr-pause-btn');
  if (pauseBtn) {
    pauseBtn.textContent = info.paused ? '▶ Resume' : '⏸ Pause';
    const hasWork = !!(status && ((status.counts && status.counts.pending > 0) || status.active || status.paused));
    pauseBtn.disabled = !hasWork;
  }
  const clearBtn = $('#asr-clear-btn');
  if (clearBtn) {
    clearBtn.disabled = !(status && status.counts && status.counts.pending > 0);
  }
}

async function refreshAsrStatus() {
  if (asrState.pollBusy) return;
  if (document.hidden) return;
  asrState.pollBusy = true;
  try {
    const status = await api('/api/asr/status');
    asrState.status = status;
    renderAsrBar();
    const activeSongId = status && status.active ? status.active.song_id : null;
    const prevActiveSongId = state.lyrics.asrActiveSongId || null;
    if (activeSongId !== prevActiveSongId && state.lyrics.songId) {
      if (activeSongId && activeSongId === state.lyrics.songId) {
        loadAsrForSong(activeSongId);
      } else if (prevActiveSongId && prevActiveSongId === state.lyrics.songId) {
        loadAsrForSong(prevActiveSongId);
      }
    }
    state.lyrics.asrActiveSongId = activeSongId;
    const modal = document.getElementById('asr-modal');
    const modalOpen = !!(modal && !modal.classList.contains('hidden'));
    if (modalOpen && asrState.modalSongId && !asrState.modalTerminal && !asrState.modalLoading) {
      await loadModalGeneration(asrState.modalSongId, { quiet: true });
    }
    if (asrState.autoInspectSongId) {
      const id = asrState.autoInspectSongId;
      try {
        const data = await api(`/api/songs/${encodeURIComponent(id)}/generation`);
        const task = data && data.task;
        if (task && task.status === 'done') {
          asrState.autoInspectSongId = null;
          renderAsrBar();
          openAsrModal(id);
        } else if (task && task.status === 'error') {
          asrState.autoInspectSongId = null;
          renderAsrBar();
          toast(`AI generation failed: ${task.error || 'unknown error'}`, 'error', 5000);
          openAsrModal(id);
        }
      } catch (_) {}
    }
  } catch (_) {
    // Server may be restarting; polling will retry.
  } finally {
    asrState.pollBusy = false;
  }
}

async function generateCurrentAsr() {
  if (asrState.busy) return;
  if (!alignState.candidate) {
    toast('Load a song in the aligner first.', 'error');
    return;
  }
  const song = alignState.candidate.song;
  const songId = song.id;
  asrState.busy = true;
  renderAsrBar();
  try {
    const res = await api(`/api/songs/${encodeURIComponent(songId)}/generate-lyrics`, {
      method: 'POST',
      body: { language: getAsrLanguage(), force: true },
    });
    asrState.autoInspectSongId = songId;
    if (res && res.status) {
      asrState.status = res.status;
      renderAsrBar();
    }
    toast(`Queued AI timing for “${song.title || 'track'}”.`, 'success');
    refreshAsrStatus();
  } catch (err) {
    asrState.autoInspectSongId = null;
    showError(err);
  } finally {
    asrState.busy = false;
    renderAsrBar();
  }
}

async function generateAllAsr() {
  if (asrState.busy) return;
  const downloaded = (alignState.stats && alignState.stats.downloaded) || 0;
  const message = `Queue AI lyric timing for every downloaded song without a generated result${downloaded ? ` (${downloaded} downloaded)` : ''}?\n\nExisting generated results are skipped; errored songs are retried.`;
  if (!window.confirm(message)) return;
  asrState.busy = true;
  renderAsrBar();
  try {
    const res = await api('/api/asr/generate-all', {
      method: 'POST',
      body: { language: getAsrLanguage(), force: false, retry_errors: true },
    });
    if (res && res.status) {
      asrState.status = res.status;
      renderAsrBar();
    }
    const bits = [`Queued ${res.enqueued || 0} song${res.enqueued === 1 ? '' : 's'}`];
    if (res.skipped_done) bits.push(`${res.skipped_done} already generated`);
    if (res.skipped_active) bits.push(`${res.skipped_active} already queued`);
    if (res.missing_files) bits.push(`${res.missing_files} missing file${res.missing_files === 1 ? '' : 's'}`);
    toast(bits.join(' · '), res.enqueued ? 'success' : 'info', 4200);
    refreshAsrStatus();
  } catch (err) {
    showError(err);
  } finally {
    asrState.busy = false;
    renderAsrBar();
  }
}

async function toggleAsrPause() {
  const paused = !!(asrState.status && asrState.status.paused);
  try {
    const status = await api(paused ? '/api/asr/resume' : '/api/asr/pause', {
      method: 'POST',
      body: {},
    });
    asrState.status = status;
    renderAsrBar();
    toast(paused ? 'Generation resumed.' : 'Generation will pause after the current song.', 'info', 2200);
  } catch (err) {
    showError(err);
  }
}

async function clearAsrPending() {
  if (!window.confirm('Remove all queued (not running) AI generation tasks?')) return;
  try {
    const res = await api('/api/asr/clear-pending', { method: 'POST', body: {} });
    if (res && res.status) {
      asrState.status = res.status;
      renderAsrBar();
    }
    toast(`Cleared ${res.cleared || 0} queued task${res.cleared === 1 ? '' : 's'}.`, 'info', 2400);
  } catch (err) {
    showError(err);
  }
}

function selectAsrTab(name) {
  for (const btn of $$('.asr-tab')) {
    btn.classList.toggle('active', btn.dataset.asrTab === name);
  }
  for (const panel of $$('.asr-tab-panel')) {
    panel.classList.toggle('hidden', panel.id !== `asr-tab-${name}`);
  }
  try { window.localStorage.setItem(ASR_TAB_KEY, name); } catch (_) {}
}

function seekAsrInspector(ms) {
  const audio = $('#asr-inspector-audio');
  if (!audio) return;
  const target = Math.max(0, Number(ms) || 0) / 1000;
  const apply = () => {
    try {
      audio.currentTime = target;
      const promise = audio.play();
      if (promise && promise.catch) promise.catch(() => {});
    } catch (_) {}
  };
  if (audio.readyState >= 1) apply();
  else {
    audio.addEventListener('loadedmetadata', apply, { once: true });
    audio.load();
  }
}

async function loadAsrResultList() {
  const sel = $('#asr-result-select');
  if (!sel) return;
  try {
    const data = await api('/api/asr/results');
    const results = (data && data.results) || [];
    const current = asrState.modalSongId || '';
    const options = ['<option value="">Open generated result…</option>'];
    for (const item of results) {
      const when = item.finished_at || item.updated_at ? ` · ${fmtRelative(item.finished_at || item.updated_at)}` : '';
      const label = `${item.title || 'Untitled'} — ${item.artists || 'Unknown artist'}${when}`;
      options.push(`<option value="${esc(item.song_id)}">${esc(label)}</option>`);
    }
    sel.innerHTML = options.join('');
    sel.value = results.some((item) => item.song_id === current) ? current : '';
  } catch (_) {}
}

function openAsrModal(songId) {
  if (!songId) return;
  const modal = $('#asr-modal');
  if (!modal) return;
  if (alignState.audio && !alignState.audio.paused) alignState.audio.pause();
  if (player.audio && !player.audio.paused) player.audio.pause();
  asrState.modalSongId = songId;
  asrState.modalData = null;
  asrState.modalTerminal = false;
  asrState.modalLrcDirty = false;
  asrState.modalAudioSongId = null;
  asrState.modalLoading = false;
  asrState.compareTabs = {};
  asrState.compareLrcDirty = {};
  asrState.compareLrcValues = {};
  modal.classList.remove('hidden');
  const audio = $('#asr-inspector-audio');
  if (audio) audio.pause();
  renderAsrModal();
  loadAsrResultList();
  loadModalGeneration(songId);
}

async function loadModalGeneration(songId, options = {}) {
  if (!songId) return;
  if (asrState.modalLoading) return;
  asrState.modalLoading = true;
  try {
    const data = await api(`/api/songs/${encodeURIComponent(songId)}/generation`);
    if (asrState.modalSongId !== songId) return;
    const prevTask = asrState.modalData && asrState.modalData.task;
    const prevStatus = prevTask ? prevTask.status : null;
    const newStatus = data && data.task ? data.task.status : null;
    asrState.modalTerminal = !(newStatus === 'pending' || newStatus === 'running');
    if (newStatus === 'done' && prevStatus !== 'done') {
      asrState.modalLrcDirty = false;
      asrState.compareLrcDirty = {};
      asrState.compareLrcValues = {};
      loadAsrResultList();
    }
    asrState.modalData = data;
    if (state.lyrics.songId === songId) {
      setPlayerAsrResult(songId, data ? data.result || null : null);
    }
    if (!options.skipRender) renderAsrModal();
  } catch (err) {
    if (asrState.modalSongId === songId) {
      asrState.modalTerminal = true;
      if (!options.quiet) showError(err);
    }
  } finally {
    asrState.modalLoading = false;
  }
}

function asrResultModels(result) {
  const models = (result && result.models) || {};
  if (!models || typeof models !== 'object') return [];
  const keys = Object.keys(models);
  if (!keys.length) return [];
  const order = ['nano', 'full'];
  const sorted = order.filter((key) => keys.includes(key))
    .concat(keys.filter((key) => !order.includes(key)));
  return sorted.map((key) => ({ key, ...models[key] }));
}

function renderAsrLineRows(lines, mode) {
  const isAsrLines = mode !== 'reference';
  return lines.map((line, idx) => {
    const ts = formatLrcTimestamp(line.time_ms);
    const badge = (isAsrLines || line.asr_only)
      ? `<span class="asr-chip ok">ASR line · ${Number(line.matched_tokens) || 0} words</span>`
      : (line.estimated
        ? '<span class="asr-chip est">estimated · no ASR match</span>'
        : `<span class="asr-chip ok">${Number(line.matched_tokens) || 0}/${Number(line.total_tokens) || 0} words matched</span>`);
    const refBit = line.ref_time_ms !== undefined && line.ref_time_ms !== null
      ? `<span class="asr-chip">online: ${formatLrcTimestamp(line.ref_time_ms)}</span>`
      : '';
    const wordBits = (line.words || []).map((w) => {
      const start = Number(w.start_ms) || 0;
      const end = Number(w.end_ms) || start;
      return `<span class="asr-word-chip" data-asr-seek="${start}" title="${esc(w.text)} ${formatLrcTimestamp(start)}–${formatLrcTimestamp(end)}">${esc(w.text)}<em>${formatLrcTimestamp(start)}</em></span>`;
    }).join(' ');
    return `<div class="asr-line-row ${line.estimated ? 'estimated' : ''}" data-asr-line-index="${idx}" data-time-ms="${Number(line.time_ms) || 0}">
      <span class="asr-line-ts">[${ts}]</span>
      <div class="asr-line-main">
        <div class="asr-line-text">${esc(line.text)}</div>
        <div class="asr-line-sub">${badge}${refBit}${wordBits ? `<span class="asr-line-words">${wordBits}</span>` : ''}</div>
      </div>
    </div>`;
  }).join('') || '<div class="muted small">No lines generated.</div>';
}

function renderAsrWordRows(words, lines, mode) {
  const isAsrLines = mode !== 'reference';
  const matchedKeys = new Set();
  for (const line of lines) {
    for (const w of (line.words || [])) {
      matchedKeys.add(`${Number(w.start_ms) || 0}|${String(w.text || '').toLowerCase()}`);
    }
  }
  return words.map((w) => {
    const start = Number(w.start_ms) || 0;
    const end = Number(w.end_ms) || start;
    const key = `${start}|${String(w.text || '').toLowerCase()}`;
    const matched = matchedKeys.has(key);
    return `<button type="button" class="asr-word-row ${matched ? '' : 'extra'}" data-asr-seek="${start}">
      <span class="word-time">${formatLrcTimestamp(start)} → ${formatLrcTimestamp(end)}</span>
      <span class="word-text">${esc(w.text)}${matched ? '' : `<span class="word-extra-tag">${isAsrLines ? 'not in generated lines' : 'not in reference lines'}</span>`}</span>
    </button>`;
  }).join('') || '<div class="muted small">No ASR words.</div>';
}

function asrModelDisplayName(model) {
  if (!model) return '';
  if (model.label) return model.label;
  if (model.key === 'nano') return 'Cohere 2.0 nano';
  if (model.key === 'full') return 'Cohere 2.0';
  return model.key || 'model';
}

function renderAsrModal() {
  const modal = $('#asr-modal');
  if (!modal) return;
  const isOpen = !modal.classList.contains('hidden');
  if (!isOpen) return;
  const data = asrState.modalData;
  const songEl = $('#asr-modal-song');
  const statusEl = $('#asr-modal-status');
  const body = $('#asr-modal-body');
  const empty = $('#asr-modal-empty');
  const genBtn = $('#asr-modal-generate-btn');
  const copyBtn = $('#asr-modal-copy-btn');
  const saveBtn = $('#asr-modal-save-btn');
  const hint = $('#asr-modal-hint');
  if (!songEl || !statusEl || !body || !empty) return;

  if (!asrState.modalSongId) {
    songEl.textContent = 'No song selected';
    statusEl.innerHTML = '';
    body.classList.add('hidden');
    empty.classList.remove('hidden');
    empty.textContent = 'Select a song to inspect.';
    return;
  }
  if (!data) {
    songEl.textContent = 'Loading…';
    statusEl.innerHTML = '';
    body.classList.add('hidden');
    empty.classList.remove('hidden');
    empty.textContent = 'Loading generation info…';
    if (genBtn) genBtn.disabled = true;
    if (copyBtn) copyBtn.disabled = true;
    if (saveBtn) saveBtn.disabled = true;
    if (hint) hint.textContent = '';
    return;
  }

  const song = data.song || {};
  const task = data.task || null;
  const result = data.result || null;
  const taskStatus = task ? task.status : null;
  const active = taskStatus === 'pending' || taskStatus === 'running';
  const modelEntries = result ? asrResultModels(result) : [];
  const isCompare = modelEntries.length > 1;
  songEl.textContent = `${song.title || 'Untitled'} — ${song.artists || 'Unknown artist'}`;

  if (genBtn) {
    genBtn.disabled = active || asrState.busy || asrState.saving;
    genBtn.textContent = active
      ? (taskStatus === 'pending' ? 'Queued…' : 'Generating…')
      : (result ? (isCompare ? '✨ Regenerate both' : '✨ Regenerate') : '✨ Generate');
  }
  if (copyBtn) {
    copyBtn.disabled = !result || active;
    copyBtn.classList.toggle('hidden', isCompare);
  }
  if (saveBtn) {
    saveBtn.disabled = !result || active || asrState.saving;
    saveBtn.textContent = asrState.saving ? 'Saving…' : 'Save lyrics to song';
    saveBtn.classList.toggle('hidden', isCompare);
  }
  if (hint) {
    if (active) hint.textContent = 'Generating on GPU — you can close this window and check back later.';
    else if (isCompare) hint.textContent = 'Both models ran on the same separated vocals — inspect side by side, then copy/save the preferred LRC.';
    else if (result) hint.textContent = 'Inspect timings/formatting, edit raw LRC if needed, then save.';
    else hint.textContent = 'No generated result yet for this song.';
  }

  if (active) {
    const progress = Math.max(0, Math.min(100, Number(task.progress) || 0));
    statusEl.innerHTML = `<span class="asr-badge gpu">${taskStatus === 'pending' ? 'QUEUED' : 'RUNNING'}</span>`
      + `<span>${esc(task.message || task.stage || '')}</span>`
      + `<span class="muted">${progress}%</span>`
      + `<div class="asr-progress-track" style="width:100%"><div class="asr-progress-fill" style="width:${progress}%"></div></div>`;
    body.classList.add('hidden');
    empty.classList.remove('hidden');
    empty.innerHTML = (taskStatus === 'pending' ? 'Queued — waiting for the GPU worker.' : 'Generating word timestamps and aligning lines (Cohere 2.0 nano + 2.0)…')
      + (task.message ? `<br><span class="muted small">${esc(task.message)}</span>` : '');
    return;
  }

  if (!result) {
    body.classList.add('hidden');
    empty.classList.remove('hidden');
    if (taskStatus === 'error' || data.result_error) {
      const errText = (task && (task.error || task.message)) || data.result_error || 'Generation failed';
      statusEl.innerHTML = `<span class="asr-badge" style="color:#ff6b6b;border-color:rgba(255,107,107,.4)">ERROR</span>`
        + `<span class="asr-warning">${esc(errText)}</span>`;
      empty.innerHTML = 'Generation failed for this song.'
        + `<br><span class="muted small">${esc(errText)}</span>`
        + '<br><span class="muted small">You can retry with Generate; check <code>~/.ghostify-web/asr/worker.log</code> for full logs.</span>';
    } else {
      statusEl.innerHTML = '';
      empty.innerHTML = 'No generated lyrics yet for this song.'
        + '<br><span class="muted small">Click <strong>✨ Generate</strong> to separate vocals (htdemucs) once, transcribe word timestamps with both Cohere 2.0 nano and Cohere 2.0, and align them to the online lyric lines.</span>';
    }
    return;
  }

  body.classList.remove('hidden');
  empty.classList.add('hidden');
  const reference = result.reference || {};
  const refLabel = reference.source ? lyricSourceLabel(reference.source) : 'none';
  const timings = result.timings || {};
  const separationS = Number(timings.separation_s) || 0;

  const speedBanner = $('#asr-speed-banner');
  const compareGrid = $('#asr-compare-grid');
  const compareRef = $('#asr-compare-reference');
  const compareRefText = $('#asr-reference-text-compare');
  const legacyGrid = $('#asr-legacy-grid');

  const audio = $('#asr-inspector-audio');
  if (audio) {
    const songId = data.song_id || asrState.modalSongId;
    if (asrState.modalAudioSongId !== songId) {
      asrState.modalAudioSongId = songId;
      audio.src = `/api/stream/${encodeURIComponent(songId)}`;
      audio.load();
    }
  }

  if (isCompare) {
    const comparison = timings.comparison || null;
    statusEl.innerHTML = '<span class="asr-badge gpu">BOTH MODELS</span>'
      + '<span class="muted small">Same separated vocals; Cohere 2.0 nano and Cohere 2.0 were transcribed and aligned independently. Use each panel’s tabs to compare lines, raw LRC and ASR words.</span>';
    metaElSetShared('#asr-meta', reference, refLabel, result, modelEntries.length);
    if (legacyGrid) legacyGrid.classList.add('hidden');
    if (compareGrid) compareGrid.classList.remove('hidden');
    if (compareRef) compareRef.classList.remove('hidden');
    if (speedBanner) {
      if (comparison && comparison.transcribe_ratio != null) {
        const ratio = Number(comparison.transcribe_ratio);
        const nanoT = Number(comparison.transcribe_nano_s) || 0;
        const fullT = Number(comparison.transcribe_full_s) || 0;
        const delta = Number(comparison.transcribe_delta_s) || 0;
        const pipeRatio = comparison.pipeline_ratio != null ? Number(comparison.pipeline_ratio) : null;
        const pipeNano = Number(comparison.pipeline_nano_s) || 0;
        const pipeFull = Number(comparison.pipeline_full_s) || 0;
        speedBanner.classList.remove('hidden', 'warn');
        speedBanner.innerHTML =
          `<span class="asr-speed-highlight">Cohere 2.0 is ${ratio.toFixed(2)}× slower than Cohere 2.0 nano</span>`
          + `<span>transcription: <strong>${fullT.toFixed(2)} s</strong> vs <strong>${nanoT.toFixed(2)} s</strong> (+${delta.toFixed(2)} s per song)</span>`
          + (pipeRatio != null
            ? `<span>per-song pipeline incl. shared separation (${separationS.toFixed(2)} s): <strong>${pipeFull.toFixed(2)} s</strong> vs <strong>${pipeNano.toFixed(2)} s</strong> (${pipeRatio.toFixed(2)}×, +${(Number(comparison.pipeline_delta_s) || 0).toFixed(2)} s)</span>`
            : '')
          + '<span class="muted small">Both models share one htdemucs pass.</span>';
      } else {
        speedBanner.classList.remove('hidden');
        speedBanner.classList.add('warn');
        speedBanner.textContent = 'Both models ran on the same vocals, but timing comparison data is missing for this result.';
      }
    }
    if (compareRefText) {
      compareRefText.textContent = reference.text
        || (reference.source ? '(reference text not stored)' : 'No online reference lyrics were available. Lines were generated from ASR pauses/punctuation.');
    }
    if (compareGrid) {
      const modelTimings = timings.models || {};
      compareGrid.innerHTML = modelEntries.map((model) => {
        const key = model.key;
        const lines = model.lines || [];
        const words = model.words || [];
        const stats = model.stats || {};
        const mode = stats.mode || model.mode || 'reference';
        const isAsrLines = mode !== 'reference';
        const estimated = lines.filter((line) => line.estimated).length;
        const matched = lines.length - estimated;
        const warnings = model.warnings || [];
        const tab = asrState.compareTabs[key] || 'lines';
        const tInfo = modelTimings[key] || model.timings || {};
        const transcribeS = Number(tInfo.transcribe_s) || 0;
        const alignS = Number(tInfo.align_s) || 0;
        const pipeTotal = Number(tInfo.pipeline_total_s) || (transcribeS + alignS + separationS);
        let speedBadge = '';
        if (comparison && key === comparison.model) {
          const ratio = Number(comparison.transcribe_ratio);
          if (isFinite(ratio) && ratio > 0) {
            speedBadge = `<span class="asr-speed-badge slow">${ratio.toFixed(2)}× slower than nano (+${(Number(comparison.transcribe_delta_s) || 0).toFixed(2)} s)</span>`;
          }
        } else if (comparison && key === comparison.baseline) {
          speedBadge = '<span class="asr-speed-badge baseline">baseline · fastest</span>';
        }
        const timingBits = [];
        if (transcribeS > 0) {
          timingBits.push(`<span>Transcribe <strong>${transcribeS.toFixed(2)} s</strong></span>`);
          timingBits.push(`<span>Align ${alignS.toFixed(2)} s</span>`);
          timingBits.push(`<span>+ shared sep ${separationS.toFixed(2)} s = <strong>${pipeTotal.toFixed(2)} s</strong></span>`);
        }
        const metaChips = [
          `<span class="asr-meta-chip">Words: <strong>${words.length}</strong></span>`,
        ];
        if (isAsrLines) {
          metaChips.push(`<span class="asr-meta-chip">ASR lines: <strong>${lines.length}</strong></span>`);
        } else {
          metaChips.push(
            `<span class="asr-meta-chip">Lines: <strong>${lines.length}</strong></span>`,
            `<span class="asr-meta-chip ok">Matched: <strong>${matched}</strong></span>`,
            `<span class="asr-meta-chip ${estimated ? 'est' : ''}">Estimated: <strong>${estimated}</strong></span>`,
            `<span class="asr-meta-chip">Coverage: <strong>${stats.coverage !== undefined ? Math.round(Number(stats.coverage) * 100) : '?'}%</strong></span>`,
          );
        }
        metaChips.push(`<span class="asr-meta-chip">Mode: <strong>${esc(mode)}</strong></span>`);
        const warningsHtml = warnings.length
          ? `<div class="asr-model-warnings">${warnings.map((w) => `<div class="asr-warning">⚠ ${esc(w)}</div>`).join('')}</div>`
          : '';
        const lrcValue = asrState.compareLrcDirty[key]
          ? String(asrState.compareLrcValues[key] ?? '')
          : String(model.lrc || '');
        const savingThis = asrState.saving && asrState.savingModel === key;
        return `<section class="asr-model-panel" data-asr-model-panel="${esc(key)}">
          <div class="asr-model-head">
            <div class="asr-model-title-row">
              <div class="asr-model-title">
                <strong>${esc(asrModelDisplayName(model))}</strong>
                <span class="asr-badge gpu">${esc(key)}</span>
                ${speedBadge}
              </div>
              <span class="asr-model-id">${esc(model.model_id || '')}</span>
            </div>
            <div class="asr-model-timing">${timingBits.join('')}</div>
          </div>
          <div class="asr-meta asr-model-meta">${metaChips.join('')}</div>
          ${warningsHtml}
          <div class="asr-tabs asr-model-tabs">
            <button type="button" class="asr-tab ${tab === 'lines' ? 'active' : ''}" data-asr-model-tab="lines" data-model="${esc(key)}">Lines</button>
            <button type="button" class="asr-tab ${tab === 'lrc' ? 'active' : ''}" data-asr-model-tab="lrc" data-model="${esc(key)}">Raw LRC</button>
            <button type="button" class="asr-tab ${tab === 'words' ? 'active' : ''}" data-asr-model-tab="words" data-model="${esc(key)}">ASR words</button>
          </div>
          <div class="asr-model-panes">
            <div class="asr-model-pane asr-lines-list ${tab === 'lines' ? '' : 'hidden'}" data-asr-model-pane="lines" data-model="${esc(key)}">${renderAsrLineRows(lines, mode)}</div>
            <div class="asr-model-pane ${tab === 'lrc' ? '' : 'hidden'}" data-asr-model-pane="lrc" data-model="${esc(key)}">
              <textarea class="asr-lrc-editor asr-compare-lrc" data-model="${esc(key)}" spellcheck="false" aria-label="${esc(asrModelDisplayName(model))} raw LRC">${esc(lrcValue)}</textarea>
            </div>
            <div class="asr-model-pane asr-words-list ${tab === 'words' ? '' : 'hidden'}" data-asr-model-pane="words" data-model="${esc(key)}">${renderAsrWordRows(words, lines, mode)}</div>
          </div>
          <div class="asr-model-actions">
            <button type="button" class="btn small ghost" data-asr-model-copy="${esc(key)}" ${active || savingThis ? 'disabled' : ''}>Copy LRC</button>
            <button type="button" class="btn small primary" data-asr-model-save="${esc(key)}" ${active || asrState.saving ? 'disabled' : ''}>${savingThis ? 'Saving…' : 'Save this LRC to song'}</button>
          </div>
        </section>`;
      }).join('');
    }
    return;
  }

  if (speedBanner) speedBanner.classList.add('hidden');
  if (compareGrid) compareGrid.classList.add('hidden');
  if (compareRef) compareRef.classList.add('hidden');
  if (legacyGrid) legacyGrid.classList.remove('hidden');

  const stats = result.stats || {};
  const lines = result.lines || [];
  const words = result.words || [];
  const mode = stats.mode || 'reference';
  const isAsrLines = mode !== 'reference';
  const warnings = result.warnings || [];
  const estimated = lines.filter((line) => line.estimated).length;
  const matched = lines.length - estimated;

  let statusHtml = '';
  if (isAsrLines) {
    const note = mode === 'asr_only'
      ? 'No online reference lyrics were available; lines are split from ASR pauses/punctuation.'
      : 'Online reference did not line up with the transcript; lines are split from ASR pauses/punctuation.';
    statusHtml = `<span class="asr-badge" style="color:var(--warning);border-color:rgba(245,158,11,.4)">${mode === 'asr_only' ? 'ASR-ONLY LINES' : 'ASR FALLBACK'}</span>`
      + `<span class="muted small">${note}</span>`;
  } else {
    statusHtml = '<span class="asr-badge gpu">REFERENCE LINES</span>'
      + '<span class="muted small">Times from ASR words; line text and line breaks from the online reference.</span>';
  }
  for (const warning of warnings) {
    statusHtml += `<div class="asr-warning" style="width:100%">⚠ ${esc(warning)}</div>`;
  }
  statusEl.innerHTML = statusHtml;

  const metaEl = $('#asr-meta');
  if (metaEl) {
    const meta = [
      `<span class="asr-meta-chip">Reference: <strong>${esc(refLabel)}</strong>${reference.timed ? ' · timed' : (reference.source ? ' · plain' : '')}</span>`,
      `<span class="asr-meta-chip">ASR words: <strong>${words.length}</strong></span>`,
    ];
    if (isAsrLines) {
      meta.push(`<span class="asr-meta-chip">ASR lines: <strong>${lines.length}</strong></span>`);
    } else {
      meta.push(
        `<span class="asr-meta-chip">Lines: <strong>${lines.length}</strong></span>`,
        `<span class="asr-meta-chip ok">Matched: <strong>${matched}</strong></span>`,
        `<span class="asr-meta-chip ${estimated ? 'est' : ''}">Estimated: <strong>${estimated}</strong></span>`,
        `<span class="asr-meta-chip">Word coverage: <strong>${stats.coverage !== undefined ? Math.round(Number(stats.coverage) * 100) : '?'}%</strong></span>`,
      );
    }
    meta.push(`<span class="asr-meta-chip">Mode: <strong>${esc(mode)}</strong></span>`);
    if (result.duration_s) meta.push(`<span class="asr-meta-chip">Duration: <strong>${fmtTime(Number(result.duration_s) || 0)}</strong></span>`);
    if (result.language) meta.push(`<span class="asr-meta-chip">Lang: <strong>${esc(result.language)}</strong></span>`);
    metaEl.innerHTML = meta.join('');
  }

  const linesCount = $('#asr-lines-count');
  if (linesCount) {
    linesCount.textContent = isAsrLines
      ? `${lines.length} ASR lines · split by pauses/punctuation`
      : `${lines.length} lines · ${matched} matched · ${estimated} estimated`;
  }
  const linesList = $('#asr-lines-list');
  if (linesList) {
    linesList.innerHTML = renderAsrLineRows(lines, mode);
  }

  const wordsList = $('#asr-tab-words');
  if (wordsList) {
    wordsList.innerHTML = renderAsrWordRows(words, lines, mode);
  }

  const lrcEditor = $('#asr-lrc-editor');
  if (lrcEditor && !asrState.modalLrcDirty) {
    lrcEditor.value = result.lrc || '';
  }
  const refEl = $('#asr-reference-text');
  if (refEl) {
    refEl.textContent = reference.text
      || (reference.source ? '(reference text not stored)' : 'No online reference lyrics were available. Lines were generated from ASR pauses/punctuation.');
  }
}

function metaElSetShared(selector, reference, refLabel, result, modelCount) {
  const metaEl = $(selector);
  if (!metaEl) return;
  const meta = [
    `<span class="asr-meta-chip">Reference: <strong>${esc(refLabel)}</strong>${reference.timed ? ' · timed' : (reference.source ? ' · plain' : '')}</span>`,
    `<span class="asr-meta-chip">Models: <strong>${modelCount}</strong> on shared vocals</span>`,
  ];
  if (result.duration_s) meta.push(`<span class="asr-meta-chip">Duration: <strong>${fmtTime(Number(result.duration_s) || 0)}</strong></span>`);
  if (result.language) meta.push(`<span class="asr-meta-chip">Lang: <strong>${esc(result.language)}</strong></span>`);
  metaEl.innerHTML = meta.join('');
}

async function generateModalSong() {
  if (asrState.busy || !asrState.modalSongId) return;
  const songId = asrState.modalSongId;
  asrState.busy = true;
  renderAsrBar();
  renderAsrModal();
  try {
    const res = await api(`/api/songs/${encodeURIComponent(songId)}/generate-lyrics`, {
      method: 'POST',
      body: { language: getAsrLanguage(), force: true },
    });
    if (asrState.modalSongId !== songId) return;
    if (res && res.status) {
      asrState.status = res.status;
      renderAsrBar();
    }
    asrState.modalTerminal = false;
    asrState.modalLrcDirty = false;
    asrState.compareTabs = {};
    asrState.compareLrcDirty = {};
    asrState.compareLrcValues = {};
    if (res && res.task) {
      if (asrState.modalData) {
        asrState.modalData.task = res.task;
        asrState.modalData.result = null;
      } else {
        asrState.modalData = {
          song_id: songId,
          song: {},
          task: res.task,
          result: null,
        };
      }
    }
    renderAsrModal();
    toast('Queued AI timing generation.', 'success');
    refreshAsrStatus();
  } catch (err) {
    showError(err);
  } finally {
    asrState.busy = false;
    renderAsrBar();
  }
}

async function syncAlignCandidateFromSaved(songId, saved) {
  if (!alignState.candidate || alignState.candidate.song.id !== songId) return;
  const candidate = alignState.candidate;
  const lyrics = saved && saved.lyrics !== undefined ? saved.lyrics : candidate.lyrics;
  const parsed = parseLrc(lyrics || '');
  candidate.lyrics = lyrics || null;
  if (saved && saved.lyrics_source !== undefined) candidate.source = saved.lyrics_source;
  if (saved && saved.lyrics_edited !== undefined) candidate.edited = !!saved.lyrics_edited;
  if (saved && saved.lyrics_offset_ms !== undefined) candidate.offset_ms = Number(saved.lyrics_offset_ms) || 0;
  candidate.lines = parsed.lines;
  candidate.synced = !!(parsed.synced && parsed.lines.length > 0);
  alignState.offsetMs = 0;
  alignState.lines = candidate.lines;
  alignState.synced = candidate.synced;
  alignState.lyricsText = candidate.lyrics;
  alignState.currentLineIndex = -1;
  recomputeAlignLoop();
  updateAlignOffsetDisplay();
  updateAlignSongHeader(candidate);
  renderAlignLyrics();
  const retryBtn = $('#align-retry-lyrics-btn');
  if (retryBtn) retryBtn.classList.toggle('hidden', !!(candidate.lyrics && alignState.synced));
  const statusEl = $('#align-lyrics-status');
  if (statusEl) {
    if (!candidate.lyrics) statusEl.textContent = 'Lyrics saved';
    else if (alignState.synced) statusEl.textContent = `${lyricSourceLabel(candidate.source)} · ${alignState.lines.length} timed lines${candidate.edited ? ' · edited' : ''}`;
    else statusEl.textContent = `${lyricSourceLabel(candidate.source)} · plain text (no timestamps)`;
  }
  setAlignStatusMessage(`Saved AI lyrics · ${alignState.lines.length} timed lines · offset reset to 0.`);
  updateAlignButtons();
  renderAlignStats();
}

function getCompareLrcTextarea(modelKey) {
  for (const el of $$('.asr-compare-lrc')) {
    if (el.dataset.model === modelKey) return el;
  }
  return null;
}

function getCompareModelEntry(modelKey) {
  const result = asrState.modalData && asrState.modalData.result;
  return asrResultModels(result).find((model) => model.key === modelKey) || null;
}

function getCompareLrcText(modelKey) {
  const textarea = getCompareLrcTextarea(modelKey);
  if (textarea) return textarea.value;
  if (asrState.compareLrcDirty[modelKey] && asrState.compareLrcValues[modelKey] !== undefined) {
    return String(asrState.compareLrcValues[modelKey]);
  }
  const entry = getCompareModelEntry(modelKey);
  return entry ? String(entry.lrc || '') : '';
}

async function saveAsrLyrics(modelKey = null) {
  if (asrState.saving || !asrState.modalSongId) return;
  const songId = asrState.modalSongId;
  let text = '';
  let label = null;
  if (modelKey) {
    const entry = getCompareModelEntry(modelKey);
    label = asrModelDisplayName(entry || { key: modelKey });
    text = getCompareLrcText(modelKey);
    asrState.compareLrcValues[modelKey] = text;
    asrState.compareLrcDirty[modelKey] = true;
  } else {
    const editor = $('#asr-lrc-editor');
    text = editor ? editor.value : '';
  }
  if (!String(text || '').trim()) {
    toast('Generated LRC is empty.', 'error');
    return;
  }
  asrState.saving = true;
  asrState.savingModel = modelKey || null;
  renderAsrModal();
  renderAsrBar();
  try {
    const saved = await api(`/api/songs/${encodeURIComponent(songId)}/lyrics`, {
      method: 'PUT',
      body: { lyrics: text, offset_ms: 0, edited: true, source: 'asr' },
    });
    if (asrState.modalData && asrState.modalData.song) {
      asrState.modalData.song.lyrics = saved.lyrics;
      asrState.modalData.song.lyrics_source = saved.lyrics_source;
      asrState.modalData.song.lyrics_edited = saved.lyrics_edited;
      asrState.modalData.song.lyrics_offset_ms = saved.lyrics_offset_ms;
    }
    const savedText = saved && saved.lyrics !== undefined ? saved.lyrics : text;
    if (modelKey) {
      delete asrState.compareLrcDirty[modelKey];
      delete asrState.compareLrcValues[modelKey];
      const res = asrState.modalData && asrState.modalData.result;
      const model = res && res.models && res.models[modelKey];
      if (model) model.lrc = savedText;
      if (res && (!res.primary_model || res.primary_model === modelKey)) res.lrc = savedText;
    } else {
      asrState.modalLrcDirty = false;
      if (asrState.modalData && asrState.modalData.result) {
        asrState.modalData.result.lrc = savedText;
      }
    }
    const rec = alignState.songs.find((song) => song.id === songId);
    if (rec) {
      rec.has_lyrics = !!saved.has_lyrics;
      rec.lyrics_source = saved.lyrics_source;
      rec.lyrics_edited = saved.lyrics_edited;
      rec.lyrics_offset_ms = saved.lyrics_offset_ms;
    }
    await syncAlignCandidateFromSaved(songId, saved);
    const rejected = alignState.review.rejected[songId];
    if (rejected && rejected.auto && rejected.reason === 'no_timed_lyrics') {
      delete alignState.review.rejected[songId];
      saveAlignReview();
    }
    alignState.sessionSkipped.delete(songId);
    if (rec) {
      rec._plainOnly = false;
      alignState.stats.missing_lyrics = alignState.songs.filter((song) => !song.has_lyrics).length;
    }
    if (state.lyrics.songId === songId) {
      setPlayerAsrResult(songId, asrState.modalData && asrState.modalData.result
        ? asrState.modalData.result
        : null);
    }
    toast(label ? `AI lyrics saved to song (${label} LRC).` : 'AI lyrics saved to song.', 'success');
    renderAsrModal();
    renderAlignStats();
  } catch (err) {
    showError(err);
  } finally {
    asrState.saving = false;
    asrState.savingModel = null;
    renderAsrModal();
    renderAsrBar();
  }
}

async function copyTextToClipboard(text, successMessage, fallbackEditor = null) {
  if (!text) return;
  try {
    await navigator.clipboard.writeText(text);
    toast(successMessage, 'success');
  } catch (_) {
    try {
      if (fallbackEditor) {
        fallbackEditor.select();
        document.execCommand('copy');
        toast(successMessage, 'success');
      } else {
        toast('Could not copy LRC.', 'error');
      }
    } catch (__) {
      toast('Could not copy LRC.', 'error');
    }
  }
}

async function copyAsrLrc(modelKey = null) {
  if (modelKey) {
    const entry = getCompareModelEntry(modelKey);
    const text = getCompareLrcText(modelKey);
    const label = asrModelDisplayName(entry || { key: modelKey });
    if (!text) return;
    await copyTextToClipboard(text, `Copied ${label} LRC to clipboard.`, getCompareLrcTextarea(modelKey));
    return;
  }
  const editor = $('#asr-lrc-editor');
  const text = editor ? editor.value : '';
  if (!text) return;
  await copyTextToClipboard(text, 'LRC copied to clipboard.', editor);
}

function initAsrFeature() {
  const langSelect = $('#asr-language');
  if (langSelect) {
    try {
      const saved = window.localStorage.getItem(ASR_LANG_KEY);
      if (saved) {
        const has = Array.from(langSelect.options).some((opt) => opt.value === saved);
        if (has) langSelect.value = saved;
      }
    } catch (_) {}
    langSelect.addEventListener('change', () => { getAsrLanguage(); });
  }
  try {
    const savedTab = window.localStorage.getItem(ASR_TAB_KEY);
    if (savedTab === 'words' || savedTab === 'lrc' || savedTab === 'reference') {
      selectAsrTab(savedTab);
    }
  } catch (_) {}

  const genCur = $('#asr-generate-current-btn');
  if (genCur) genCur.addEventListener('click', generateCurrentAsr);
  const genAll = $('#asr-generate-all-btn');
  if (genAll) genAll.addEventListener('click', generateAllAsr);
  const inspectBtn = $('#asr-inspect-btn');
  if (inspectBtn) {
    inspectBtn.addEventListener('click', () => {
      if (alignState.candidate) openAsrModal(alignState.candidate.song.id);
      else toast('No song loaded in the aligner.', 'error');
    });
  }
  const pauseBtn = $('#asr-pause-btn');
  if (pauseBtn) pauseBtn.addEventListener('click', toggleAsrPause);
  const clearBtn = $('#asr-clear-btn');
  if (clearBtn) clearBtn.addEventListener('click', clearAsrPending);

  const modalGen = $('#asr-modal-generate-btn');
  if (modalGen) modalGen.addEventListener('click', generateModalSong);
  const modalSave = $('#asr-modal-save-btn');
  if (modalSave) modalSave.addEventListener('click', () => saveAsrLyrics());
  const modalCopy = $('#asr-modal-copy-btn');
  if (modalCopy) modalCopy.addEventListener('click', () => copyAsrLrc());
  const resultSelect = $('#asr-result-select');
  if (resultSelect) {
    resultSelect.addEventListener('change', () => {
      const id = resultSelect.value;
      if (id) openAsrModal(id);
    });
  }
  const lrcEditor = $('#asr-lrc-editor');
  if (lrcEditor) {
    lrcEditor.addEventListener('input', () => { asrState.modalLrcDirty = true; });
  }
  const modal = $('#asr-modal');
  if (modal) {
    modal.addEventListener('input', (event) => {
      const compareEditor = event.target.closest('.asr-compare-lrc');
      if (compareEditor) {
        const key = compareEditor.dataset.model;
        asrState.compareLrcDirty[key] = true;
        asrState.compareLrcValues[key] = compareEditor.value;
      }
    });
    modal.addEventListener('click', (event) => {
      const modelTab = event.target.closest('[data-asr-model-tab]');
      if (modelTab) {
        const key = modelTab.dataset.model;
        const tabName = modelTab.dataset.asrModelTab;
        asrState.compareTabs[key] = tabName;
        const panel = modelTab.closest('.asr-model-panel');
        if (panel) {
          for (const btn of panel.querySelectorAll('[data-asr-model-tab]')) {
            btn.classList.toggle('active', btn === modelTab);
          }
          for (const pane of panel.querySelectorAll('[data-asr-model-pane]')) {
            pane.classList.toggle('hidden', pane.dataset.asrModelPane !== tabName);
          }
        }
        return;
      }
      const modelCopy = event.target.closest('[data-asr-model-copy]');
      if (modelCopy) {
        copyAsrLrc(modelCopy.dataset.asrModelCopy);
        return;
      }
      const modelSave = event.target.closest('[data-asr-model-save]');
      if (modelSave) {
        saveAsrLyrics(modelSave.dataset.asrModelSave);
        return;
      }
      const tab = event.target.closest('[data-asr-tab]');
      if (tab) {
        selectAsrTab(tab.dataset.asrTab);
        return;
      }
      const seekEl = event.target.closest('[data-asr-seek]');
      if (seekEl) {
        event.stopPropagation();
        seekAsrInspector(Number(seekEl.dataset.asrSeek) || 0);
        return;
      }
      const lineEl = event.target.closest('[data-asr-line-index]');
      if (lineEl) {
        seekAsrInspector(Number(lineEl.dataset.timeMs) || 0);
      }
    });
  }
  for (const btn of $$('.asr-tab')) {
    btn.addEventListener('click', () => selectAsrTab(btn.dataset.asrTab));
  }

  renderAsrBar();
  refreshAsrStatus();
  window.setInterval(refreshAsrStatus, 1800);
}

// ---------------------------------------------------------------------------
// Auto alignment dataset generation dashboard
// ---------------------------------------------------------------------------

const AUTO_ALIGN_POLL_MS = 1600;
const AUTO_ALIGN_MODE_KEY = 'ghostify.autoAlign.mode.v1';

function aalStoredMode() {
  try {
    return window.localStorage.getItem(AUTO_ALIGN_MODE_KEY) === 'nonrigid' ? 'nonrigid' : 'rigid';
  } catch (_) {
    return 'rigid';
  }
}

const autoAlignState = {
  status: null,
  tasks: [],
  total: 0,
  tab: 'current',
  search: '',
  limit: 60,
  selectedId: null,
  selectedSig: '',
  detail: null,
  detailTab: 'map',
  mode: aalStoredMode(),
  pollBusy: false,
  actionBusy: false,
  searchTimer: null,
  initialized: false,
  lastAudioSongId: null,
  lyricsCollectStatus: null,
};

function aalModeLabel(mode) {
  return mode === 'nonrigid' ? 'Non-rigid · per-line timings' : 'Rigid · global Δt';
}

function aalModeShort(mode) {
  return mode === 'nonrigid' ? 'per-line' : 'rigid';
}

function aalModeOfTask(task) {
  const raw = task && ((task.params && task.params.mode) || task.mode);
  return raw === 'nonrigid' ? 'nonrigid' : 'rigid';
}

function aalModeOfResult(result, task) {
  const raw = result && (result.mode || result.alignment_mode);
  if (raw === 'nonrigid') return 'nonrigid';
  if (raw === 'rigid') return 'rigid';
  return task ? aalModeOfTask(task) : 'rigid';
}

function aalThresholdsFor(mode) {
  const status = autoAlignState.status || {};
  if (mode === 'nonrigid') {
    return status.nonrigid_thresholds || {
      min_success_score: 0.65,
      min_token_coverage: 0.55,
      min_reliable_line_ratio: 0.55,
      min_reliable_lines: 2,
    };
  }
  return status.thresholds || {
    min_success_score: 0.72,
    min_token_coverage: 0.55,
    min_line_ratio: 0.55,
    min_timing_inlier_ratio: 0.75,
    min_timing_inlier_lines: 2,
  };
}

function aalEstimateMethodLabel(method) {
  if (method === 'lrclib_proportional_interpolation') return 'LRCLIB original-time proportion between reliable before/after';
  if (method === 'lrclib_context_linear_interpolation') return 'local LRCLIB-time mapping from reliable context';
  if (method === 'lrclib_proportional_extrapolation') return 'LRCLIB original-time extrapolation';
  if (method === 'before_after_average') return 'average of nearest reliable before/after';
  if (method === 'before_after_interpolation') return 'interpolated between reliable before/after';
  if (method === 'after_extrapolated') return 'extrapolated before first reliable line';
  if (method === 'before_extrapolated') return 'extrapolated after last reliable line';
  return 'estimated';
}

function aalPct(value, digits = 0) {
  if (value === null || value === undefined || value === '') return '—';
  const num = Number(value);
  if (!isFinite(num)) return '—';
  return `${(num * 100).toFixed(digits)}%`;
}

function aalSignedMs(value) {
  if (value === null || value === undefined || value === '') return '—';
  const num = Number(value);
  if (!isFinite(num)) return '—';
  const rounded = Math.round(num);
  return `${rounded > 0 ? '+' : ''}${rounded} ms`;
}

function aalTs(value) {
  if (value === null || value === undefined || value === '') return '--:--';
  return formatLrcTimestamp(Number(value));
}

function aalStatusLabel(status) {
  if (status === 'running') return 'Running';
  if (status === 'pending') return 'Queued';
  if (status === 'approved') return 'Approved';
  if (status === 'rejected') return 'Rejected';
  return status || 'Unknown';
}

function aalStatusChipClass(status) {
  if (status === 'approved') return 'ok';
  if (status === 'rejected') return 'warn';
  if (status === 'running') return 'info';
  return 'muted';
}

function aalStatusChip(status) {
  return `<span class="aal-chip ${aalStatusChipClass(status)}">${esc(aalStatusLabel(status))}</span>`;
}

function aalCurrentTaskFromListView() {
  const id = autoAlignState.selectedId;
  if (!id) return null;
  return autoAlignState.tasks.find((task) => task.song_id === id) || null;
}

function renderAutoAlignStatus() {
  const status = autoAlignState.status;
  if (!status) return;
  const counts = status.counts || {};
  const thresholds = aalThresholdsFor(autoAlignState.mode);
  const downloaded = Number(status.downloaded || 0);
  const total = Number(counts.total || 0);
  const statsEl = $('#aal-stats');
  if (statsEl) {
    const thresholdBits = [];
    if (thresholds.min_success_score != null) thresholdBits.push(`score ≥ ${Math.round(Number(thresholds.min_success_score) * 100)}%`);
    if (thresholds.min_token_coverage != null) thresholdBits.push(`coverage ≥ ${Math.round(Number(thresholds.min_token_coverage) * 100)}%`);
    if (autoAlignState.mode === 'nonrigid') {
      if (thresholds.min_reliable_line_ratio != null) thresholdBits.push(`reliable lines ≥ ${Math.round(Number(thresholds.min_reliable_line_ratio) * 100)}%`);
    } else if (thresholds.min_timing_inlier_ratio != null) {
      thresholdBits.push(`timing inliers ≥ ${Math.round(Number(thresholds.min_timing_inlier_ratio) * 100)}%`);
    }
    statsEl.innerHTML = `<strong>${downloaded}</strong> downloaded · <strong>${total}</strong> in dataset queue/ledger · ${counts.approved || 0} approved · ${counts.rejected || 0} rejected · mode: ${esc(aalModeShort(autoAlignState.mode))}${thresholdBits.length ? ` · auto-approve: ${esc(thresholdBits.join(' · '))}` : ''}`;
  }

  const modeBadge = $('#aal-mode-badge');
  if (modeBadge) {
    modeBadge.textContent = autoAlignState.mode === 'nonrigid'
      ? 'Cohere 2.0 full → per-line first-word timing'
      : 'Cohere 2.0 full → rigid Δt';
  }
  const modeSelect = $('#aal-mode-select');
  if (modeSelect && modeSelect.value !== autoAlignState.mode) modeSelect.value = autoAlignState.mode;
  const approvedSub = $('#aal-approved-sub');
  if (approvedSub) {
    approvedSub.textContent = autoAlignState.mode === 'nonrigid'
      ? 'original lyrics + per-line times'
      : 'original lyrics + Δt';
  }

  const set = (id, value) => { const el = $(id); if (el) el.textContent = String(value); };
  set('#aal-count-current', Number(counts.pending || 0) + Number(counts.running || 0));
  set('#aal-count-approved', Number(counts.approved || 0));
  set('#aal-count-rejected', Number(counts.rejected || 0));
  set('#aal-count-unqueued', Number(status.unqueued || 0));
  set('#aal-count-downloaded', downloaded);
  set('#aal-tab-count-current', Number(counts.pending || 0) + Number(counts.running || 0));
  set('#aal-tab-count-approved', Number(counts.approved || 0));
  set('#aal-tab-count-rejected', Number(counts.rejected || 0));
  set('#aal-tab-count-all', total);

  const pausedBadge = $('#aal-paused-badge');
  if (pausedBadge) pausedBadge.classList.toggle('hidden', !status.paused);
  const pauseBtn = $('#aal-pause-btn');
  if (pauseBtn) pauseBtn.textContent = status.paused ? '▶ Resume' : 'Pause';

  const active = status.active;
  const next = status.next;
  const titleEl = $('#aal-current-title');
  const stageEl = $('#aal-current-stage');
  const msgEl = $('#aal-current-msg');
  const nextEl = $('#aal-next-msg');
  const fill = $('#aal-progress-fill');
  if (active) {
    const who = [active.title || 'Untitled', active.artists || ''].filter(Boolean).join(' — ');
    if (titleEl) titleEl.textContent = who;
    if (stageEl) stageEl.textContent = active.stage || 'running';
    if (msgEl) {
      const elapsedS = Math.max(0, Math.round(Number(active.elapsed_ms || 0) / 1000));
      msgEl.textContent = `${active.message || 'Working…'} · ${Number(active.progress || 0)}% · ${elapsedS}s elapsed`;
    }
    if (fill) fill.style.width = `${Math.max(0, Math.min(100, Number(active.progress || 0)))}%`;
  } else {
    const queued = Number(counts.pending || 0) + Number(counts.running || 0);
    if (status.paused) {
      if (titleEl) titleEl.textContent = queued ? 'Paused' : 'Idle';
      if (stageEl) stageEl.textContent = 'paused';
      if (msgEl) msgEl.textContent = queued ? `${queued} song(s) waiting in the queue. Press Resume to continue.` : 'Queue is empty. Press Generate dataset to start.';
    } else if (next) {
      if (titleEl) titleEl.textContent = 'Waiting for worker…';
      if (stageEl) stageEl.textContent = 'queued';
      if (msgEl) msgEl.textContent = 'The background worker will claim the next song shortly.';
    } else {
      if (titleEl) titleEl.textContent = 'Idle';
      if (stageEl) stageEl.textContent = 'idle';
      if (msgEl) msgEl.textContent = autoAlignState.mode === 'nonrigid'
        ? 'No auto-alignment tasks queued. Click Generate dataset to process downloaded songs with Cohere 2.0 full + per-line calculated timings.'
        : 'No auto-alignment tasks queued. Click Generate dataset to process downloaded songs with Cohere 2.0 full + rigid Δt.';
    }
    if (fill) fill.style.width = '0%';
  }
  if (nextEl) {
    if (active && next) {
      nextEl.textContent = `Up next: ${next.title || 'Untitled'}${next.artists ? ` — ${next.artists}` : ''}`;
    } else if (!active && next) {
      nextEl.textContent = `Next: ${next.title || 'Untitled'}${next.artists ? ` — ${next.artists}` : ''}`;
    } else {
      const last = status.last_finished_at ? `Last finished ${fmtRelative(status.last_finished_at)}` : '';
      nextEl.textContent = last;
    }
  }
}

function renderAutoAlignTaskList() {
  const container = $('#aal-list');
  const meta = $('#aal-list-meta');
  if (!container) return;
  const tasks = autoAlignState.tasks || [];
  if (meta) meta.textContent = autoAlignState.total > tasks.length
    ? `Showing ${tasks.length} of ${autoAlignState.total}`
    : `${tasks.length} song${tasks.length === 1 ? '' : 's'}`;
  if (!tasks.length) {
    let message = 'No auto-alignment tasks yet.';
    if (autoAlignState.tab === 'current') {
      message = autoAlignState.mode === 'nonrigid'
        ? 'No songs queued or running. Click “Generate dataset (all downloaded)” to start the full Cohere 2.0 + per-line timing pipeline.'
        : 'No songs queued or running. Click “Generate dataset (all downloaded)” to start the full Cohere 2.0 + rigid Δt pipeline.';
    } else if (autoAlignState.tab === 'approved') {
      message = autoAlignState.mode === 'nonrigid'
        ? 'No approved songs yet. High-confidence songs will appear here with their original internet lyrics + per-line calculated timings.'
        : 'No approved songs yet. High-confidence songs will appear here with their original internet lyrics + one global Δt applied.';
    } else if (autoAlignState.tab === 'rejected') {
      message = 'No rejected songs yet. Low-confidence, plain-lyric or failed songs will appear here for review.';
    } else if (autoAlignState.search) {
      message = 'No tasks match this search.';
    }
    container.innerHTML = `<div class="aal-empty muted">${esc(message)}</div>`;
  } else {
    container.innerHTML = tasks.map((task) => {
      const selected = task.song_id === autoAlignState.selectedId;
      const taskMode = aalModeOfTask(task);
      const taskThresholds = aalThresholdsFor(taskMode);
      const scoreThreshold = Number(taskThresholds.min_success_score || 0.65);
      const scoreVal = task.success_score;
      const scoreClass = scoreVal == null ? '' : (Number(scoreVal) >= scoreThreshold ? 'ok' : 'warn');
      const chips = [];
      chips.push(`<span class="aal-chip info">${esc(aalModeShort(taskMode))}</span>`);
      if (scoreVal != null) chips.push(`<span class="aal-chip ${scoreClass}">score <strong>${esc(aalPct(scoreVal))}</strong></span>`);
      if (taskMode === 'nonrigid') {
        if (task.matched_line_ratio != null) chips.push(`<span class="aal-chip">reliable <strong>${esc(aalPct(task.matched_line_ratio))}</strong></span>`);
      } else {
        if (task.delta_ms != null) chips.push(`<span class="aal-chip">Δt <strong>${esc(aalSignedMs(task.delta_ms))}</strong></span>`);
        if (task.timing_inlier_ratio != null) chips.push(`<span class="aal-chip">timing <strong>${esc(aalPct(task.timing_inlier_ratio))}</strong></span>`);
      }
      if (task.token_coverage != null) chips.push(`<span class="aal-chip">cov <strong>${esc(aalPct(task.token_coverage))}</strong></span>`);
      if (task.reference_source) chips.push(`<span class="aal-chip">${esc(task.reference_source)}</span>`);
      const progress = Math.max(0, Math.min(100, Number(task.progress || 0)));
      const showProgress = task.status === 'running' || task.status === 'pending';
      return `
        <div class="aal-task${selected ? ' selected' : ''}${task.status === 'running' ? ' running' : ''}" data-aal-task-id="${esc(task.song_id)}" role="button" tabindex="0">
          <div class="aal-task-top">
            <div style="min-width:0">
              <div class="aal-task-title">${esc(task.title || 'Untitled')}</div>
              <div class="aal-task-artist">${esc(task.artists || 'Unknown artist')}</div>
            </div>
            ${aalStatusChip(task.status)}
          </div>
          <div class="aal-task-metrics">${chips.join('')}</div>
          ${showProgress ? `<div class="aal-task-progress"><div style="width:${progress}%"></div></div>` : ''}
          <div class="aal-task-msg">${esc(task.message || task.reason || '')}</div>
        </div>`;
    }).join('');
  }
  const more = $('#aal-load-more-btn');
  if (more) more.classList.toggle('hidden', autoAlignState.total <= tasks.length);
  const search = $('#aal-search');
  if (search && document.activeElement !== search) search.value = autoAlignState.search;
  for (const tab of $$('[data-aal-tab]', $('#view-auto-align'))) {
    tab.classList.toggle('active', tab.dataset.aalTab === autoAlignState.tab);
  }
}

function aalMetricCard(label, value, sub, cls = '') {
  return `<div class="aal-metric ${cls}"><span>${esc(label)}</span><strong>${esc(value)}</strong>${sub ? `<small>${esc(sub)}</small>` : ''}</div>`;
}

function aalRenderChecks(result, mode = 'rigid') {
  const checks = (result && result.checks) || null;
  if (!checks || typeof checks !== 'object') return '';
  const thresholds = (result && result.thresholds) || aalThresholdsFor(mode);
  const labels = {
    success_score: `score ≥ ${aalPct(thresholds.min_success_score)}`,
    token_coverage: `coverage ≥ ${aalPct(thresholds.min_token_coverage)}`,
    line_ratio: `lines ≥ ${aalPct(thresholds.min_line_ratio)}`,
    reliable_line_ratio: `reliable lines ≥ ${aalPct(thresholds.min_reliable_line_ratio)}`,
    reliable_lines: `reliable lines ≥ ${thresholds.min_reliable_lines ?? '—'}`,
    timing_inlier_ratio: `timing inliers ≥ ${aalPct(thresholds.min_timing_inlier_ratio)}`,
    timing_inlier_lines: `inlier lines ≥ ${thresholds.min_timing_inlier_lines ?? '—'}`,
  };
  const keys = Object.keys(checks);
  if (!keys.length) return '';
  return `<div class="aal-checks">${keys.map((key) => `
    <span class="aal-chip ${checks[key] ? 'ok' : 'bad'}">${checks[key] ? '✓' : '✗'} ${esc(labels[key] || key)}</span>`).join('')}</div>`;
}

function aalRenderLineMapping(result, mode = 'rigid') {
  const lines = (result && result.lines) || [];
  if (!lines.length) return '<div class="aal-empty muted">No original lyric lines were extracted for this song.</div>';
  const nonrigid = (mode === 'nonrigid') || !!(result && result.mode === 'nonrigid');
  if (nonrigid) {
    return `<div class="aal-line-list">${lines.map((line) => {
      const reliable = !!line.reliable;
      const status = line.status || (reliable ? 'matched' : (line.matched ? 'uncertain' : 'unmatched'));
      const origTime = line.time_ms;
      const firstTime = line.asr_time_ms != null
        ? line.asr_time_ms
        : (line.first_word && line.first_word.asr_start_ms != null ? line.first_word.asr_start_ms : null);
      const calcTime = line.calculated_time_ms != null ? line.calculated_time_ms : line.shifted_time_ms;
      const firstWord = line.first_word || {};
      const matchedWords = line.matched_words || line.words || [];
      const estimate = line.estimated_from || null;
      const chips = [];
      if (reliable) chips.push('<span class="aal-chip ok">matched first word</span>');
      else if (status === 'uncertain') chips.push('<span class="aal-chip warn">uncertain · estimated</span>');
      else chips.push('<span class="aal-chip warn">unmatched · estimated</span>');
      if (firstWord.match === 'exact') chips.push('<span class="aal-chip ok">first word exact</span>');
      else if (firstWord.match === 'fuzzy') chips.push('<span class="aal-chip info">first word fuzzy</span>');
      else chips.push('<span class="aal-chip warn">first word not found</span>');
      chips.push(`<span class="aal-chip">${Number(line.matched_tokens) || 0}/${Number(line.total_tokens) || 0} tokens</span>`);
      if (line.match_confidence != null) chips.push(`<span class="aal-chip">conf ${esc(aalPct(line.match_confidence))}</span>`);
      if (estimate) chips.push(`<span class="aal-chip">${esc(aalEstimateMethodLabel(estimate.method))}</span>`);
      let estimateNote = '';
      if (estimate) {
        const bits = [];
        if (estimate.before_line_index != null) bits.push(`before line #${Number(estimate.before_line_index) + 1} ${esc(aalTs(estimate.before_time_ms))}`);
        if (estimate.after_line_index != null) bits.push(`after line #${Number(estimate.after_line_index) + 1} ${esc(aalTs(estimate.after_time_ms))}`);
        if (estimate.before_original_time_ms != null && estimate.after_original_time_ms != null) {
          bits.push(`LRCLIB ${esc(aalTs(estimate.before_original_time_ms))}→${esc(aalTs(estimate.after_original_time_ms))}`);
        }
        if (estimate.line_original_time_ms != null) bits.push(`line LRCLIB ${esc(aalTs(estimate.line_original_time_ms))}`);
        if (estimate.original_fraction != null) bits.push(`original position ${Math.round(Number(estimate.original_fraction) * 100)}%`);
        if (estimate.spacing_ms != null) bits.push(`spacing ${esc(aalSignedMs(estimate.spacing_ms))}`);
        if (bits.length) estimateNote = `<div class="aal-line-words">Estimated from ${bits.join(' + ')} (${esc(aalEstimateMethodLabel(estimate.method))})</div>`;
      }
      return `
        <div class="aal-line-row ${reliable ? '' : 'unmatched'}">
          <div class="aal-line-times">
            ${origTime != null
              ? `<button type="button" class="aal-time-btn muted-time" data-aal-seek="${Number(origTime)}" title="Original internet timestamp (overwritten in the calculated output)">orig ${esc(aalTs(origTime))}</button>`
              : ''}
            ${firstTime != null
              ? `<button type="button" class="aal-time-btn gen-time" data-aal-seek="${Number(firstTime)}" title="${reliable ? 'Cohere 2.0 first-word start time used for this line' : 'Low-confidence first-word candidate (not used for calculated timing)'}">2.0 first ${esc(aalTs(firstTime))}</button>`
              : '<span class="aal-chip">no first-word match</span>'}
            ${calcTime != null
              ? `<button type="button" class="aal-time-btn" data-aal-seek="${Number(calcTime)}" title="Calculated output timestamp (overwrites the lyric timing)">→ ${esc(aalTs(calcTime))}</button>`
              : ''}
          </div>
          <div class="aal-line-body">
            <div class="aal-line-text">${esc(line.text || '')}</div>
            <div class="aal-line-meta">${chips.join('')}</div>
            ${matchedWords.length ? `<div class="aal-line-words">2.0 words: ${matchedWords.map((word) => `<b>${esc(word.text || '')}</b> ${esc(aalTs(word.start_ms))}`).join(' · ')}</div>` : ''}
            ${estimateNote}
          </div>
        </div>`;
    }).join('')}</div>`;
  }
  return `<div class="aal-line-list">${lines.map((line) => {
    const matched = !!line.matched;
    const timingInlier = !!line.timing_inlier;
    const rowCls = !matched ? 'unmatched' : (timingInlier ? '' : 'timing-bad');
    const origTime = line.time_ms;
    const genTime = line.asr_time_ms;
    const shifted = line.shifted_time_ms;
    const residual = line.residual_ms;
    const matchedWords = line.matched_words || line.words || [];
    const chips = [];
    chips.push(`<span class="aal-chip ${matched ? 'ok' : 'warn'}">${matched ? `${Number(line.matched_tokens) || 0}/${Number(line.total_tokens) || 0} tokens` : 'unmatched'}</span>`);
    if (line.delta_candidate_ms != null) chips.push(`<span class="aal-chip">line Δt ${esc(aalSignedMs(line.delta_candidate_ms))}</span>`);
    if (residual != null) chips.push(`<span class="aal-chip ${timingInlier ? 'ok' : 'bad'}">residual ${esc(aalSignedMs(residual))}</span>`);
    if (line.timing_inlier) chips.push('<span class="aal-chip ok">timing inlier</span>');
    return `
      <div class="aal-line-row ${rowCls}">
        <div class="aal-line-times">
          ${origTime != null
            ? `<button type="button" class="aal-time-btn muted-time" data-aal-seek="${Number(origTime)}" title="Seek to original internet timestamp">${esc(aalTs(origTime))}</button>`
            : '<span class="aal-time-btn muted-time">--:--</span>'}
          ${genTime != null
            ? `<button type="button" class="aal-time-btn gen-time" data-aal-seek="${Number(genTime)}" title="Seek to matched Cohere 2.0 word timestamp">2.0 ${esc(aalTs(genTime))}</button>`
            : '<span class="aal-chip">no 2.0 match</span>'}
          ${shifted != null
            ? `<button type="button" class="aal-time-btn" data-aal-seek="${Number(shifted)}" title="Seek to shifted output timestamp">→ ${esc(aalTs(shifted))}</button>`
            : ''}
        </div>
        <div class="aal-line-body">
          <div class="aal-line-text">${esc(line.text || '')}</div>
          <div class="aal-line-meta">${chips.join('')}</div>
          ${matchedWords.length ? `<div class="aal-line-words">2.0 words: ${matchedWords.map((word) => `<b>${esc(word.text || '')}</b> ${esc(aalTs(word.start_ms))}`).join(' · ')}</div>` : ''}
        </div>
      </div>`;
  }).join('')}</div>`;
}

function aalRenderGeneratedLines(result) {
  const lines = (result && result.generated && result.generated.lines) || [];
  if (!lines.length) return '<div class="aal-empty muted">No Cohere 2.0 generated lines were captured for this song.</div>';
  return `<div class="aal-line-list">${lines.map((line) => `
    <div class="aal-line-row">
      <div class="aal-line-times">
        <button type="button" class="aal-time-btn gen-time" data-aal-seek="${Number(line.time_ms) || 0}" title="Seek to generated timestamp">2.0 ${esc(aalTs(line.time_ms))}</button>
      </div>
      <div class="aal-line-body">
        <div class="aal-line-text">${esc(line.text || '')}</div>
        <div class="aal-line-meta">
          <span class="aal-chip info">${esc(line.asr_only ? 'ASR-only line' : `${Number(line.matched_tokens) || 0} words`)}</span>
          ${Number(line.total_tokens) ? `<span class="aal-chip">${Number(line.total_tokens)} tokens</span>` : ''}
        </div>
      </div>
    </div>`).join('')}</div>`;
}

function renderAutoAlignDetail() {
  const container = $('#aal-detail');
  const audio = $('#aal-audio');
  const audioTitle = $('#aal-audio-title');
  if (!container) return;
  const detail = autoAlignState.detail;
  if (!detail) {
    container.innerHTML = '<div class="aal-empty muted">Select a song from the list to inspect original internet lyrics, Cohere 2.0 generated lines, timings and match evidence.</div>';
    return;
  }
  const task = detail.task || {};
  const song = detail.song || {};
  const result = detail.result || null;
  const songId = detail.song_id || task.song_id || '';
  const taskMode = aalModeOfTask(task);
  const mode = result ? aalModeOfResult(result, task) : taskMode;
  const nonrigid = mode === 'nonrigid';

  if (audio && audioTitle) {
    if (autoAlignState.lastAudioSongId !== songId) {
      autoAlignState.lastAudioSongId = songId;
      audio.pause();
      if (songId) {
        audio.src = `/api/stream/${encodeURIComponent(songId)}`;
        audio.load();
      } else {
        audio.removeAttribute('src');
      }
    }
    audioTitle.textContent = [song.title || task.title || 'Untitled', song.artists || task.artists || ''].filter(Boolean).join(' — ');
  }

  const status = task.status || 'pending';
  const running = status === 'pending' || status === 'running';
  const approved = status === 'approved';
  const verdictCls = approved ? 'approved' : (status === 'rejected' ? 'rejected' : 'running');
  const verdictTitle = approved
    ? (nonrigid
      ? '✓ Approved — original lyrics with per-line calculated timings'
      : '✓ Approved — original internet lyrics + single rigid Δt')
    : (status === 'rejected' ? '⚠ Needs review — not auto-approved' : (status === 'running' ? 'Running pipeline…' : 'Queued'));
  const msg = result && result.message ? result.message : (task.message || '');
  const reason = task.reason || (result && result.reason) || '';
  const reference = (result && result.reference) || {};
  const refSource = task.reference_source || reference.source || song.lyrics_source || '—';
  const metrics = (result && result.metrics) || {
    success_score: task.success_score,
    token_coverage: task.token_coverage,
    matched_line_ratio: task.matched_line_ratio,
    timing_inlier_ratio: task.timing_inlier_ratio,
    line_success_rate: task.line_success_rate,
  };
  const thresholds = (result && result.thresholds) || aalThresholdsFor(mode);
  const delta = result && result.delta_ms != null ? result.delta_ms : task.delta_ms;
  const score = metrics.success_score;
  const scoreCls = score == null ? '' : (Number(score) >= Number(thresholds.min_success_score || 0.65) ? 'good' : 'bad');
  const covCls = metrics.token_coverage == null ? '' : (Number(metrics.token_coverage) >= Number(thresholds.min_token_coverage || 0.55) ? 'good' : 'bad');
  const timingCls = metrics.timing_inlier_ratio == null ? '' : (Number(metrics.timing_inlier_ratio) >= Number(thresholds.min_timing_inlier_ratio || 0.75) ? 'good' : 'bad');
  const reliableCls = metrics.reliable_line_ratio == null && metrics.matched_line_ratio == null
    ? ''
    : (Number(metrics.reliable_line_ratio ?? metrics.matched_line_ratio) >= Number(thresholds.min_reliable_line_ratio || 0.55) ? 'good' : 'bad');

  const outputLrc = result
    ? (nonrigid ? String(result.calculated_lrc || result.shifted_lrc || '') : String(result.shifted_lrc || ''))
    : '';
  const hasTimedOriginal = !!(result && result.original_lyrics && result.reference && result.reference.timed !== false);
  const canApprove = nonrigid
    ? !!(result && result.original_lyrics && outputLrc)
    : (hasTimedOriginal && !!result && (delta != null || hasTimedOriginal));
  const canCopyShifted = !!outputLrc;
  const originalSummary = [
    refSource !== '—' ? `source: ${refSource}` : '',
    reference.timed === false
      ? (nonrigid ? 'plain lyrics (timings calculated)' : 'untimed/plain lyrics')
      : (reference.timed ? 'timed LRC' : ''),
    reference.line_count ? `${reference.line_count} reference lines` : '',
    `duration ${fmtDurationMs(song.duration_ms || 0)}`,
  ].filter(Boolean).join(' · ');

  const actions = [];
  if (!running) {
    if (!approved && canApprove) {
      actions.push(`<button type="button" class="btn small primary" data-aal-action="approve" title="${nonrigid ? 'Approve and save the original lyrics with calculated per-line timestamps to the song' : 'Approve and save the shifted original lyrics to the song'}">${nonrigid ? '✓ Approve &amp; apply calculated timings' : '✓ Approve &amp; apply original lyrics'}</button>`);
    }
    if (approved) {
      actions.push(`<button type="button" class="btn small danger" data-aal-action="reject" title="Move this approved song to the needs-review list">Mark for review</button>`);
    }
    actions.push(`<button type="button" class="btn small" data-aal-action="requeue" title="Re-run the Cohere 2.0 full + ${nonrigid ? 'per-line timing' : 'rigid Δt'} pipeline for this song">↻ Re-run pipeline</button>`);
  }

  let progressHtml = '';
  if (running) {
    const progress = Math.max(0, Math.min(100, Number(task.progress || 0)));
    progressHtml = `
      <div class="aal-verdict running">
        <strong>${status === 'running' ? `Running · ${esc(task.stage || 'working')}` : 'Queued'}</strong>
        <div class="aal-verdict-line">${esc(msg || 'Waiting for the GPU worker…')} · ${progress}%</div>
        <div class="progress-track" style="margin-top:7px"><div class="progress-fill" style="width:${progress}%"></div></div>
      </div>`;
  }

  let metricsHtml = '';
  if (result || !running) {
    if (nonrigid) {
      const reliableCount = metrics.reliable_lines != null ? metrics.reliable_lines : metrics.matched_lines;
      metricsHtml = `
        <div class="aal-metrics-grid">
          ${aalMetricCard('Success score', aalPct(score), `threshold ≥ ${aalPct(thresholds.min_success_score)}`, scoreCls)}
          ${aalMetricCard('Token coverage', aalPct(metrics.token_coverage), `threshold ≥ ${aalPct(thresholds.min_token_coverage)}`, covCls)}
          ${aalMetricCard('Reliable lines', metrics.total_ref_lines ? `${reliableCount ?? 0}/${metrics.total_ref_lines}` : '—', `ratio ${aalPct(metrics.reliable_line_ratio ?? metrics.matched_line_ratio)}`, reliableCls)}
          ${aalMetricCard('Estimated lines', metrics.estimated_lines ?? '—', `ratio ${aalPct(metrics.estimated_line_ratio)}`)}
          ${aalMetricCard('Exact first words', metrics.first_word_matched_lines != null ? `${metrics.exact_first_word_lines ?? 0}/${metrics.first_word_matched_lines}` : '—', `exact ratio ${aalPct(metrics.exact_first_word_ratio)}`)}
          ${aalMetricCard('No global Δt', '—', 'per-line timings override original')}
          ${aalMetricCard('Uncertain / unmatched', (metrics.uncertain_lines != null || metrics.unmatched_lines != null) ? `${metrics.uncertain_lines ?? 0} / ${metrics.unmatched_lines ?? 0}` : '—', 'first word missing or low confidence')}
          ${aalMetricCard('Cohere 2.0 words', result && result.generated ? (result.generated.words || []).length : (metrics.asr_words ?? '—'), `ref tokens ${metrics.total_ref_tokens ?? '—'}`)}
        </div>`;
    } else {
      metricsHtml = `
        <div class="aal-metrics-grid">
          ${aalMetricCard('Success score', aalPct(score), `threshold ≥ ${aalPct(thresholds.min_success_score)}`, scoreCls)}
          ${aalMetricCard('Token coverage', aalPct(metrics.token_coverage), `threshold ≥ ${aalPct(thresholds.min_token_coverage)}`, covCls)}
          ${aalMetricCard('Matched lines', metrics.total_ref_lines ? `${metrics.matched_lines ?? 0}/${metrics.total_ref_lines}` : '—', `ratio ${aalPct(metrics.matched_line_ratio)}`)}
          ${aalMetricCard('Timing inliers', metrics.matched_lines ? `${metrics.timing_inlier_lines ?? 0}/${metrics.matched_lines}` : '—', `ratio ${aalPct(metrics.timing_inlier_ratio)}`, timingCls)}
          ${aalMetricCard('Line success', aalPct(metrics.line_success_rate), 'timing-inlier lines / all lines')}
          ${aalMetricCard('Global Δt', aalSignedMs(delta), result && result.approved_manually ? 'manually approved' : 'single offset for every line')}
          ${aalMetricCard('Median residual', metrics.median_abs_residual_ms != null ? `${metrics.median_abs_residual_ms} ms` : '—', metrics.p90_abs_residual_ms != null ? `p90 ${metrics.p90_abs_residual_ms} ms` : '', '')}
          ${aalMetricCard('Cohere 2.0 words', result && result.generated ? (result.generated.words || []).length : (metrics.asr_words ?? '—'), `ref tokens ${metrics.total_ref_tokens ?? '—'}`)}
        </div>`;
    }
  }

  const warnings = [];
  if (result && Array.isArray(result.warnings)) {
    for (const warning of result.warnings) {
      if (warning && !warnings.includes(warning)) warnings.push(warning);
    }
  }
  if (status === 'rejected' && task.error && !warnings.includes(task.error)) warnings.push(task.error);
  const warningsHtml = warnings.length
    ? `<div class="aal-warnings">${warnings.map((warning) => `<div>⚠ ${esc(warning)}</div>`).join('')}</div>`
    : '';

  let approveBox = '';
  if (!running && result) {
    if (approved) {
      approveBox = nonrigid
        ? `<div class="aal-approve-box">
            <span class="aal-chip ok">approved</span>
            <span class="aal-delta-hint">Applied to song lyrics: original lyric text with <strong>per-line calculated timestamps</strong> (matched lines use the first 2.0 word; uncertain lines use estimates). No global Δt was used.</span>
          </div>`
        : `<div class="aal-approve-box">
            <span class="aal-chip ok">approved</span>
            <span class="aal-delta-hint">Applied to song lyrics: original internet lyrics shifted by <strong>${esc(aalSignedMs(delta))}</strong> (not the generated text).</span>
          </div>`;
    } else if (canApprove) {
      approveBox = nonrigid
        ? `<div class="aal-approve-box">
            <span class="aal-chip ok">overwrite timings</span>
            <span class="aal-delta-hint">Saves the original lyric text with per-line calculated timestamps: reliable lines use their first 2.0 word; missing/low-confidence lines keep their LRCLIB original-time proportion between reliable neighbors (with local context extrapolation). Original timestamps are overwritten.</span>
            <button type="button" class="btn small primary" data-aal-action="approve">✓ Approve &amp; apply calculated timings</button>
          </div>`
        : `<div class="aal-approve-box">
            <label>Global Δt (ms) <input id="aal-delta-input" type="number" step="10" value="${delta != null ? esc(String(Math.round(Number(delta)))) : ''}" placeholder="e.g. -120"></label>
            <span class="aal-delta-hint">${delta != null ? `Suggested ${esc(aalSignedMs(delta))} · ` : ''}one shift applied to every original line; approve to save original lyrics + Δt to the song.</span>
            <button type="button" class="btn small primary" data-aal-action="approve">✓ Approve with Δt</button>
          </div>`;
    } else {
      approveBox = `<div class="aal-approve-box">
        <span class="aal-chip warn">manual review only</span>
        <span class="aal-delta-hint">${nonrigid
          ? 'No reliable first-word matches were found; per-line calculated timings are not available for this song.'
          : (reference.timed === false ? 'Original lyrics are plain text (no timestamps); a rigid Δt cannot be applied automatically.' : 'No timed original lyrics were available for this song.')}</span>
      </div>`;
    }
  }

  const detailTab = autoAlignState.detailTab || 'map';
  const detailTabs = [
    ['map', nonrigid ? 'Per-line mapping' : 'Line mapping', (result && result.lines ? result.lines.length : 0)],
    ['original', 'Original internet LRC', result && result.original_lyrics ? String(result.original_lyrics).split(/\r?\n/).filter((l) => l.trim()).length : 0],
    ['generated', 'Generated 2.0 lines', (result && result.generated && result.generated.lines ? result.generated.lines.length : 0)],
    ['shifted', nonrigid ? 'Calculated LRC' : 'Shifted LRC', outputLrc ? outputLrc.split(/\r?\n/).filter((l) => l.trim()).length : 0],
  ];
  let paneHtml = '';
  if (detailTab === 'map') {
    paneHtml = result ? aalRenderLineMapping(result, mode) : '<div class="aal-empty muted">No alignment result has been written yet.</div>';
  } else if (detailTab === 'original') {
    paneHtml = result && result.original_lyrics
      ? `<pre class="aal-pre">${esc(result.original_lyrics)}</pre>`
      : '<div class="aal-empty muted">No original internet lyrics were saved for this task.</div>';
  } else if (detailTab === 'generated') {
    paneHtml = result ? aalRenderGeneratedLines(result) : '<div class="aal-empty muted">No Cohere 2.0 generated lines yet.</div>';
  } else if (detailTab === 'shifted') {
    paneHtml = outputLrc
      ? `<pre class="aal-pre">${esc(outputLrc)}</pre>`
      : `<div class="aal-empty muted">${nonrigid ? 'No calculated LRC output is available because no reliable first-word matches were found.' : 'No shifted LRC output is available. A Δt is required to shift the original timed lyrics.'}</div>`;
  }

  container.innerHTML = `
    <div class="aal-detail-head">
      <div style="min-width:0">
        <div class="aal-detail-title">${esc(song.title || task.title || 'Untitled')}</div>
        <div class="aal-detail-sub">${esc(song.artists || task.artists || 'Unknown artist')} · ${esc(originalSummary || 'No reference metadata')}${song.audio_path ? '' : ''}</div>
      </div>
      <div class="aal-detail-actions">
        ${aalStatusChip(status)}
        ${actions.join('')}
      </div>
    </div>

    ${progressHtml}

    <div class="aal-verdict ${verdictCls}">
      <strong>${esc(verdictTitle)}</strong>
      ${reason ? ` <span class="aal-chip ${status === 'approved' ? 'ok' : 'warn'}">${esc(reason)}</span>` : ''}
      <div class="aal-verdict-line">${esc(msg || 'No message recorded.')}</div>
    </div>

    ${metricsHtml}
    ${aalRenderChecks(result, mode)}
    ${warningsHtml}
    ${approveBox}

    <div class="aal-detail-tabs" role="tablist">
      ${detailTabs.map(([key, label, count]) => `
        <button type="button" class="aal-detail-tab${detailTab === key ? ' active' : ''}" data-aal-detail-tab="${key}">${esc(label)} <span class="muted">${count}</span></button>`).join('')}
      ${canCopyShifted ? `<button type="button" class="btn tiny ghost" data-aal-action="copy-shifted" style="margin-left:auto">${nonrigid ? 'Copy calculated LRC' : 'Copy shifted LRC'}</button>` : ''}
    </div>
    <div class="aal-detail-pane-content">${paneHtml}</div>
  `;
}

async function loadAutoAlignDetail(songId, options = {}) {
  if (!songId) {
    autoAlignState.detail = null;
    autoAlignState.selectedSig = '';
    renderAutoAlignDetail();
    return;
  }
  try {
    const data = await api(`/api/auto-align/songs/${encodeURIComponent(songId)}`);
    if (autoAlignState.selectedId !== songId) return;
    autoAlignState.detail = data;
    const task = data.task || {};
    autoAlignState.selectedSig = `${task.status}:${task.finished_at || ''}:${task.result_path || ''}:${task.reason || ''}`;
    renderAutoAlignDetail();
  } catch (err) {
    if (autoAlignState.selectedId !== songId) return;
    if (!options.silent) showError(err);
    if (err && err.status === 404 && options.clearOnMissing) {
      autoAlignState.selectedId = null;
      autoAlignState.detail = null;
      autoAlignState.selectedSig = '';
      renderAutoAlignTaskList();
      renderAutoAlignDetail();
      return;
    }
    autoAlignState.detail = null;
    autoAlignState.selectedSig = '';
    const container = $('#aal-detail');
    if (container) container.innerHTML = `<div class="aal-empty muted">${esc(err.message || 'Could not load task detail.')}</div>`;
  }
}

function selectAutoAlignTask(songId) {
  if (!songId) return;
  if (autoAlignState.selectedId === songId && autoAlignState.detail) return;
  autoAlignState.selectedId = songId;
  autoAlignState.detail = null;
  autoAlignState.selectedSig = '';
  renderAutoAlignTaskList();
  renderAutoAlignDetail();
  loadAutoAlignDetail(songId);
}

async function refreshAutoAlignStatus(options = {}) {
  try {
    autoAlignState.status = await api('/api/auto-align/status');
    renderAutoAlignStatus();
  } catch (err) {
    if (!options.silent) showError(err);
  }
}

async function refreshAutoAlignTasks(options = {}) {
  const params = new URLSearchParams({
    status: autoAlignState.tab,
    limit: String(autoAlignState.limit),
    offset: '0',
    q: autoAlignState.search || '',
  });
  try {
    const data = await api(`/api/auto-align/tasks?${params.toString()}`);
    autoAlignState.tasks = data.tasks || [];
    autoAlignState.total = Number(data.total || 0);
    if (!autoAlignState.selectedId && autoAlignState.tasks.length) {
      autoAlignState.selectedId = autoAlignState.tasks[0].song_id;
      renderAutoAlignTaskList();
      await loadAutoAlignDetail(autoAlignState.selectedId, { silent: true });
    } else {
      renderAutoAlignTaskList();
      const selectedTask = autoAlignState.tasks.find((task) => task.song_id === autoAlignState.selectedId);
      if (selectedTask) {
        const sig = `${selectedTask.status}:${selectedTask.finished_at || ''}:${selectedTask.result_path || ''}:${selectedTask.reason || ''}`;
        if (sig !== autoAlignState.selectedSig) {
          await loadAutoAlignDetail(selectedTask.song_id, { silent: true });
        } else if (autoAlignState.detail && autoAlignState.detail.task && (selectedTask.status === 'running' || selectedTask.status === 'pending')) {
          autoAlignState.detail.task = selectedTask;
          renderAutoAlignDetail();
        }
      } else if (autoAlignState.selectedId && autoAlignState.detail && autoAlignState.detail.task) {
        // The selected task left this tab (e.g. the running song just finished).
        // Reload its detail so the inspector shows the terminal verdict instead
        // of staying frozen on the last running progress snapshot.
        const oldStatus = autoAlignState.detail.task.status;
        if (oldStatus === 'pending' || oldStatus === 'running') {
          await loadAutoAlignDetail(autoAlignState.selectedId, { silent: true, clearOnMissing: true });
        }
      }
    }
  } catch (err) {
    if (!options.silent) showError(err);
  }
}

function renderLyricsCollectorStatus() {
  const status = autoAlignState.lyricsCollectStatus;
  const bar = $('#aal-lyrics-collect-bar');
  const textEl = $('#aal-lyrics-collect-text');
  const fill = $('#aal-lyrics-collect-progress');
  const btn = $('#aal-collect-lyrics-btn');
  const pauseBtn = $('#aal-lyrics-collect-pause');
  const cancelBtn = $('#aal-lyrics-collect-cancel');
  const lyricless = status && status.lyricless_songs != null ? Number(status.lyricless_songs) : null;
  if (btn) {
    const running = !!(status && status.running);
    btn.disabled = running || lyricless === 0;
    btn.textContent = running
      ? 'Fetching lyrics…'
      : (lyricless != null ? `✨ Fetch lyrics for all lyricless songs (${lyricless})` : '✨ Fetch lyrics for all lyricless songs');
  }
  if (!bar) return;
  const active = !!(status && (status.running || status.paused));
  const hasRun = !!(status && (Number(status.total || 0) > 0 || Number(status.processed || 0) > 0));
  if (!status || (!active && !hasRun)) {
    bar.classList.add('hidden');
    return;
  }
  bar.classList.remove('hidden');
  if (textEl) {
    if (active) {
      const bits = [
        `${Number(status.processed) || 0}/${Number(status.total) || 0} processed`,
        `found ${Number(status.found) || 0}`,
        `not found ${Number(status.not_found) || 0}`,
      ];
      if (Number(status.errors)) bits.push(`${Number(status.errors)} errors`);
      if (Number(status.skipped)) bits.push(`${Number(status.skipped)} already had lyrics`);
      if (lyricless != null) bits.push(`${lyricless} lyricless left`);
      if (status.paused) bits.push('Paused');
      textEl.textContent = bits.join(' · ');
    } else {
      const bits = [
        `Finished: found ${Number(status.found) || 0} of ${Number(status.total) || 0}`,
        `not found ${Number(status.not_found) || 0}`,
      ];
      if (Number(status.errors)) bits.push(`${Number(status.errors)} errors`);
      if (lyricless != null) bits.push(`${lyricless} lyricless songs remain`);
      textEl.textContent = bits.join(' · ');
    }
  }
  if (fill) fill.style.width = `${Math.max(0, Math.min(100, Number(status.percent) || 0))}%`;
  if (pauseBtn) {
    pauseBtn.disabled = !status.running;
    pauseBtn.textContent = status.paused ? '▶ Resume' : '⏸ Pause';
  }
  if (cancelBtn) cancelBtn.disabled = !status.running;
}

async function refreshLyricsCollectorStatus(options = {}) {
  try {
    autoAlignState.lyricsCollectStatus = await api('/api/lyrics/collect-missing/status');
    renderLyricsCollectorStatus();
  } catch (err) {
    if (!options.silent) showError(err);
  }
}

async function pollAutoAlignLive(force = false) {
  if (!force && state.view !== 'auto-align') return;
  if (autoAlignState.pollBusy) return;
  autoAlignState.pollBusy = true;
  try {
    await refreshAutoAlignStatus({ silent: !force });
    await refreshLyricsCollectorStatus({ silent: !force });
    if (!autoAlignState.status) return;
    await refreshAutoAlignTasks({ silent: !force });
  } catch (err) {
    if (force) showError(err);
  } finally {
    autoAlignState.pollBusy = false;
  }
}

function setAutoAlignTab(tab, options = {}) {
  if (!['current', 'approved', 'rejected', 'all'].includes(tab)) return;
  autoAlignState.tab = tab;
  autoAlignState.limit = 60;
  if (!options.keepSelection) {
    // Prefer selecting the first task of the new tab once the list refreshes.
    autoAlignState.selectedId = null;
    autoAlignState.detail = null;
    autoAlignState.selectedSig = '';
  }
  renderAutoAlignTaskList();
  if (!options.keepSelection) renderAutoAlignDetail();
  refreshAutoAlignTasks({ silent: true });
}

function seekAutoAlignAudio(ms) {
  const audio = $('#aal-audio');
  if (!audio || !audio.getAttribute('src')) return;
  const value = Number(ms);
  if (!isFinite(value) || value < 0) return;
  try {
    audio.currentTime = value / 1000;
    if (audio.paused) {
      const p = audio.play();
      if (p && typeof p.catch === 'function') p.catch(() => {});
    }
  } catch (_) {}
}

function exportAutoAlignApproved() {
  return api('/api/auto-align/export').then((data) => {
    const records = (data && data.records) || [];
    if (!records.length) {
      toast('No approved songs to export yet.', 'error');
      return;
    }
    const jsonl = records.map((record) => JSON.stringify(record)).join('\n') + '\n';
    const blob = new Blob([jsonl], { type: 'application/x-ndjson;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    const stamp = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
    link.href = url;
    link.download = `ghostify-auto-align-dataset-${stamp}.jsonl`;
    document.body.appendChild(link);
    link.click();
    link.remove();
    window.setTimeout(() => URL.revokeObjectURL(url), 5000);
    toast(`Exported ${records.length} approved song${records.length === 1 ? '' : 's'} (original lyrics + timings + MP3 path).`, 'success', 3200);
  }).catch(showError);
}

async function handleAutoAlignAction(action, target) {
  if (!action) return;
  if (autoAlignState.actionBusy && !['copy-shifted', 'refresh'].includes(action)) return;
  let restoreButton = null;
  try {
    if (action === 'refresh') {
      await pollAutoAlignLive(true);
      return;
    }
    if (action === 'export') {
      await exportAutoAlignApproved();
      return;
    }
    if (action === 'copy-shifted') {
      const result = autoAlignState.detail && autoAlignState.detail.result;
      const task = autoAlignState.detail && autoAlignState.detail.task;
      const detailMode = result ? aalModeOfResult(result, task) : 'rigid';
      const text = result && (detailMode === 'nonrigid' ? (result.calculated_lrc || result.shifted_lrc) : result.shifted_lrc);
      if (text) await copyTextToClipboard(text, detailMode === 'nonrigid' ? 'Copied calculated LRC to clipboard.' : 'Copied shifted LRC to clipboard.');
      return;
    }
    autoAlignState.actionBusy = true;
    if (action === 'collect-lyrics') {
      const status = await api('/api/lyrics/collect-missing', { method: 'POST', body: {} });
      autoAlignState.lyricsCollectStatus = status;
      renderLyricsCollectorStatus();
      if (status.running) {
        toast(`Collecting lyrics for ${status.total || 0} lyricless song(s) (40 LRCLIB requests/min queue)…`, 'success', 3600);
      } else {
        toast('No lyricless songs found.', 'info', 2600);
      }
      return;
    }
    if (action === 'collect-lyrics-pause') {
      const paused = !!(autoAlignState.lyricsCollectStatus && autoAlignState.lyricsCollectStatus.paused);
      const status = await api(`/api/lyrics/collect-missing/${paused ? 'resume' : 'pause'}`, { method: 'POST', body: {} });
      autoAlignState.lyricsCollectStatus = status;
      renderLyricsCollectorStatus();
      toast(paused ? 'Lyrics collector resumed.' : 'Lyrics collector paused after in-flight fetches.', 'info', 2400);
      return;
    }
    if (action === 'collect-lyrics-cancel') {
      const status = await api('/api/lyrics/collect-missing/cancel', { method: 'POST', body: {} });
      autoAlignState.lyricsCollectStatus = status;
      renderLyricsCollectorStatus();
      toast('Stopping lyrics collector…', 'info', 2400);
      return;
    }
    if (action === 'reset-all') {
      const ok = window.confirm(
        'FULL RESET: stop current auto-alignment/GPU work and delete ALL auto-align tasks, result files, ASR cache/results, temp stems, and reset lyrics saved by auto-align?\n\nThis cannot be undone. You can then rebuild the dataset from scratch.'
      );
      if (!ok) {
        autoAlignState.actionBusy = false;
        return;
      }
      const summary = await api('/api/auto-align/reset-all', { method: 'POST', body: {} });
      if (summary.status) {
        autoAlignState.status = summary.status;
        renderAutoAlignStatus();
      }
      autoAlignState.selectedId = null;
      autoAlignState.detail = null;
      autoAlignState.selectedSig = '';
      autoAlignState.tab = 'current';
      autoAlignState.tasks = [];
      autoAlignState.total = 0;
      renderAutoAlignTaskList();
      renderAutoAlignDetail();
      await refreshLyricsCollectorStatus({ silent: true });
      await pollAutoAlignLive(true);
      toast(
        `Full reset done · ${summary.deleted_auto_align_tasks || 0} auto-align tasks, ` +
        `${summary.deleted_asr_tasks || 0} ASR tasks, ` +
        `${(summary.removed_auto_align_results || 0) + (summary.removed_asr_results || 0)} result files deleted · ` +
        `${summary.songs_lyrics_reset || 0} auto-align lyrics reset.`,
        'success',
        5000
      );
      return;
    }
    if (action === 'start-all' || action === 'start-lyrics' || action === 'start-force') {
      const force = action === 'start-force';
      const runMode = autoAlignState.mode;
      const runLabel = aalModeLabel(runMode);
      if (force && !window.confirm(`Re-run the full Cohere 2.0 + ${runMode === 'nonrigid' ? 'per-line timing' : 'rigid Δt'} pipeline for every downloaded song, including already approved/rejected ones?`)) {
        autoAlignState.actionBusy = false;
        return;
      }
      const fetchMissingLyrics = action !== 'start-lyrics';
      const body = {
        only_with_lyrics: true,
        fetch_missing_lyrics: fetchMissingLyrics,
        force,
        retry_rejected: false,
        mode: runMode,
      };
      if (target && target.tagName === 'BUTTON') {
        restoreButton = { el: target, text: target.textContent };
        target.disabled = true;
        target.textContent = fetchMissingLyrics ? 'Preparing lyrics…' : 'Queueing…';
      }
      const summary = await api('/api/auto-align/enqueue-all', { method: 'POST', body });
      if (summary.status) {
        autoAlignState.status = summary.status;
        renderAutoAlignStatus();
      }
      const lyricsBit = summary.fetched_lyrics
        ? ` · fetched LRCLIB lyrics for ${summary.fetched_lyrics} song(s)`
        : '';
      const skippedNoLyricsBit = summary.skipped_no_lyrics
        ? ` · ${summary.skipped_no_lyrics} without ${fetchMissingLyrics ? 'fetched' : 'stored'} lyrics skipped`
        : '';
      toast(`Queued ${summary.enqueued || 0} song(s) for ${runLabel}` +
        `${lyricsBit}` +
        `${summary.skipped_approved ? ` · ${summary.skipped_approved} already approved` : ''}` +
        `${summary.skipped_rejected ? ` · ${summary.skipped_rejected} rejected (use Retry rejected)` : ''}` +
        `${skippedNoLyricsBit}.`, 'success', 4200);
      if ((summary.enqueued || 0) > 0 && autoAlignState.tab !== 'current') {
        setAutoAlignTab('current');
      } else {
        await pollAutoAlignLive(true);
      }
      return;
    }
    if (action === 'retry-rejected') {
      const runMode = autoAlignState.mode;
      const summary = await api('/api/auto-align/retry-rejected', { method: 'POST', body: { mode: runMode } });
      if (summary.status) {
        autoAlignState.status = summary.status;
        renderAutoAlignStatus();
      }
      toast(`Re-queued ${summary.enqueued || 0} rejected song(s) for ${aalModeLabel(runMode)}${summary.missing_files ? ` · ${summary.missing_files} missing audio` : ''}.`, 'success');
      if ((summary.enqueued || 0) > 0) setAutoAlignTab('current');
      else await pollAutoAlignLive(true);
      return;
    }
    if (action === 'pause') {
      const paused = !!(autoAlignState.status && autoAlignState.status.paused);
      const status = await api(`/api/auto-align/${paused ? 'resume' : 'pause'}`, { method: 'POST', body: {} });
      autoAlignState.status = status;
      renderAutoAlignStatus();
      toast(paused ? 'Auto-alignment queue resumed.' : 'Auto-alignment queue paused after the current song.', 'info', 2200);
      await refreshAutoAlignTasks({ silent: true });
      return;
    }
    if (action === 'clear-pending') {
      if (!window.confirm('Remove all queued (not running) auto-alignment songs?')) {
        autoAlignState.actionBusy = false;
        return;
      }
      const res = await api('/api/auto-align/clear-pending', { method: 'POST', body: {} });
      if (res.status) {
        autoAlignState.status = res.status;
        renderAutoAlignStatus();
      }
      toast(`Cleared ${res.cleared || 0} queued song(s).`, 'info');
      await pollAutoAlignLive(true);
      return;
    }
    const songId = autoAlignState.selectedId || (target && target.dataset && target.dataset.songId);
    if (!songId) throw new Error('Select a song first.');
    if (action === 'approve') {
      let deltaVal = null;
      const input = $('#aal-delta-input');
      const raw = input ? String(input.value || '').trim() : '';
      if (raw !== '') {
        deltaVal = Number(raw);
        if (!isFinite(deltaVal)) throw new Error('Delta t must be a number in milliseconds.');
        deltaVal = Math.round(deltaVal);
      }
      const detail = await api(`/api/auto-align/songs/${encodeURIComponent(songId)}/approve`, {
        method: 'POST',
        body: { delta_ms: deltaVal },
      });
      if (detail.status) {
        autoAlignState.status = detail.status;
        renderAutoAlignStatus();
      }
      autoAlignState.detail = detail;
      autoAlignState.selectedId = songId;
      autoAlignState.detailTab = autoAlignState.detailTab || 'map';
      const task = detail.task || {};
      autoAlignState.selectedSig = `${task.status}:${task.finished_at || ''}:${task.result_path || ''}:${task.reason || ''}`;
      renderAutoAlignDetail();
      const approvedTask = detail.task || {};
      const approvedMode = detail.result ? aalModeOfResult(detail.result, approvedTask) : 'rigid';
      toast(approvedMode === 'nonrigid'
        ? `Approved “${(detail.song && detail.song.title) || 'song'}” — original lyrics with per-line calculated timings.`
        : `Approved “${(detail.song && detail.song.title) || 'song'}” — original lyrics shifted by ${aalSignedMs(detail.result && detail.result.delta_ms)}.`, 'success', 3200);
      await refreshAutoAlignTasks({ silent: true });
      return;
    }
    if (action === 'reject') {
      if (autoAlignState.detail && autoAlignState.detail.task && autoAlignState.detail.task.status === 'approved') {
        if (!window.confirm('Move this approved song to the needs-review/rejected list?')) {
          autoAlignState.actionBusy = false;
          return;
        }
      }
      const detail = await api(`/api/auto-align/songs/${encodeURIComponent(songId)}/reject`, {
        method: 'POST',
        body: { reason: 'manual_review' },
      });
      if (detail.status) {
        autoAlignState.status = detail.status;
        renderAutoAlignStatus();
      }
      autoAlignState.detail = detail;
      autoAlignState.selectedId = songId;
      const task = detail.task || {};
      autoAlignState.selectedSig = `${task.status}:${task.finished_at || ''}:${task.result_path || ''}:${task.reason || ''}`;
      renderAutoAlignDetail();
      toast('Marked for review.', 'info', 2200);
      await refreshAutoAlignTasks({ silent: true });
      return;
    }
    if (action === 'requeue') {
      const detailTask = autoAlignState.detail && autoAlignState.detail.task;
      const detailResult = autoAlignState.detail && autoAlignState.detail.result;
      const taskMode = detailResult ? aalModeOfResult(detailResult, detailTask) : (detailTask ? aalModeOfTask(detailTask) : autoAlignState.mode);
      const res = await api(`/api/auto-align/songs/${encodeURIComponent(songId)}/enqueue`, {
        method: 'POST',
        body: { force: true, retry_rejected: true, mode: taskMode },
      });
      if (res.status) {
        autoAlignState.status = res.status;
        renderAutoAlignStatus();
      }
      toast(`Queued for Cohere 2.0 full + ${taskMode === 'nonrigid' ? 'per-line timing' : 'rigid Δt'} re-run.`, 'success');
      autoAlignState.selectedSig = '';
      setAutoAlignTab('current', { keepSelection: true });
      await pollAutoAlignLive(true);
      return;
    }
  } catch (err) {
    showError(err);
  } finally {
    autoAlignState.actionBusy = false;
    if (restoreButton && restoreButton.el) {
      restoreButton.el.disabled = false;
      restoreButton.el.textContent = restoreButton.text;
    }
  }
}

function enterAutoAlignView() {
  if (!autoAlignState.initialized) return;
  renderAutoAlignStatus();
  renderAutoAlignTaskList();
  pollAutoAlignLive(true);
}

function leaveAutoAlignView() {
  const audio = $('#aal-audio');
  if (audio && !audio.paused) audio.pause();
}

function initAutoAlignFeature() {
  autoAlignState.initialized = true;
  const view = $('#view-auto-align');
  if (view) {
    view.addEventListener('click', (event) => {
      const tabBtn = event.target.closest('[data-aal-tab]');
      if (tabBtn) {
        setAutoAlignTab(tabBtn.dataset.aalTab);
        return;
      }
      const taskBtn = event.target.closest('[data-aal-task-id]');
      if (taskBtn) {
        selectAutoAlignTask(taskBtn.dataset.aalTaskId);
        return;
      }
      const detailTab = event.target.closest('[data-aal-detail-tab]');
      if (detailTab) {
        autoAlignState.detailTab = detailTab.dataset.aalDetailTab;
        renderAutoAlignDetail();
        return;
      }
      const seekEl = event.target.closest('[data-aal-seek]');
      if (seekEl) {
        event.stopPropagation();
        seekAutoAlignAudio(Number(seekEl.dataset.aalSeek));
        return;
      }
      const actionEl = event.target.closest('[data-aal-action]');
      if (actionEl) {
        handleAutoAlignAction(actionEl.dataset.aalAction, actionEl);
      }
    });
    view.addEventListener('keydown', (event) => {
      if (event.key !== 'Enter' && event.key !== ' ') return;
      const taskBtn = event.target.closest('[data-aal-task-id]');
      if (taskBtn) {
        event.preventDefault();
        selectAutoAlignTask(taskBtn.dataset.aalTaskId);
      }
    });
  }
  const search = $('#aal-search');
  if (search) {
    search.addEventListener('input', () => {
      autoAlignState.search = search.value.trim();
      autoAlignState.limit = 60;
      if (autoAlignState.searchTimer) window.clearTimeout(autoAlignState.searchTimer);
      autoAlignState.searchTimer = window.setTimeout(() => {
        autoAlignState.searchTimer = null;
        if (state.view === 'auto-align') refreshAutoAlignTasks({ silent: true });
      }, 250);
    });
  }
  const loadMore = $('#aal-load-more-btn');
  if (loadMore) {
    loadMore.addEventListener('click', () => {
      autoAlignState.limit = Math.min(500, autoAlignState.limit + 60);
      refreshAutoAlignTasks({ silent: true });
    });
  }
  const modeSelect = $('#aal-mode-select');
  if (modeSelect) {
    modeSelect.value = autoAlignState.mode;
    modeSelect.addEventListener('change', () => {
      autoAlignState.mode = modeSelect.value === 'nonrigid' ? 'nonrigid' : 'rigid';
      try {
        window.localStorage.setItem(AUTO_ALIGN_MODE_KEY, autoAlignState.mode);
      } catch (_) {}
      renderAutoAlignStatus();
      renderAutoAlignTaskList();
      if (autoAlignState.detail) renderAutoAlignDetail();
    });
  }
  const audio = $('#aal-audio');
  if (audio) {
    audio.addEventListener('play', () => {
      if (player.audio && !player.audio.paused) player.audio.pause();
      if (alignState.audio && !alignState.audio.paused) alignState.audio.pause();
    });
  }
  if (player.audio) {
    player.audio.addEventListener('play', () => {
      if (audio && !audio.paused) audio.pause();
    });
  }
  renderAutoAlignStatus();
  renderAutoAlignTaskList();
  renderAutoAlignDetail();
  window.setInterval(() => {
    if (state.view === 'auto-align' && !document.hidden) pollAutoAlignLive(false);
  }, AUTO_ALIGN_POLL_MS);
}

async function init() {
  bindEvents();
  initAsrFeature();
  initAlignFeature();
  initAutoAlignFeature();
  try {
    state.settings = await api('/api/settings');
    renderSettingsForm();
  } catch (err) {
    showError(err);
  }
  await loadLibrary();
  renderPlayerInitialState();
  window.setInterval(pollQueue, 1200);
  pollQueue();
}

function renderPlayerInitialState() {
  player.audio.volume = player.volume;
  player.audio.muted = player.muted;
  updatePlayerDisplays();
  updatePlayIcons();
  renderPlaybackQueue();
  updateLyricsHeader();
  renderLyricsDisplay();
}

init();




