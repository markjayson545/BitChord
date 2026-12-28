import type {
  BrowseResponse,
  LyricsResultDto,
  PreviewResponse,
  SearchFilter,
  SearchPageResponse,
  SearchSuggestionsResponse,
  SuggestionsResponse,
  TrackDto,
  TvStateSnapshot,
} from './types';

const GUEST_ID_KEY = 'bitchord_guest_id';
const GUEST_TOKEN_KEY = 'bitchord_guest_token';

export function getGuestId(): string {
  try {
    let id = localStorage.getItem(GUEST_ID_KEY);
    if (!id || id.length < 6) {
      id =
        typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
          ? crypto.randomUUID()
          : `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;
      localStorage.setItem(GUEST_ID_KEY, id);
    }
    return id;
  } catch {
    return 'guest-ephemeral';
  }
}

export function getGuestToken(): string | null {
  try {
    const token = localStorage.getItem(GUEST_TOKEN_KEY);
    return token && token.length >= 16 ? token : null;
  } catch {
    return null;
  }
}

function storeGuestSession(guestId: string, token: string): void {
  try {
    localStorage.setItem(GUEST_ID_KEY, guestId);
    localStorage.setItem(GUEST_TOKEN_KEY, token);
  } catch {
    // ignore storage errors
  }
}

function authHeaders(extra: Record<string, string> = {}): Record<string, string> {
  const token = getGuestToken();
  return token ? { ...extra, Authorization: `Bearer ${token}` } : extra;
}

export async function ensureGuestSession(
  initialName?: string,
): Promise<{ guestId: string; guestName: string | null; token: string } | null> {
  try {
    const cleanName = initialName?.trim().slice(0, 24) || undefined;
    const res = await fetch('/api/guest/session', {
      method: 'POST',
      credentials: 'same-origin',
      headers: authHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify(cleanName ? { guestName: cleanName } : {}),
    });
    if (!res.ok) return null;
    const data = (await res.json()) as {
      guestId: string;
      guestName?: string | null;
      token: string;
    };
    if (data.guestId && data.token) {
      storeGuestSession(data.guestId, data.token);
    }
    return {
      guestId: data.guestId,
      guestName: data.guestName?.trim() || null,
      token: data.token,
    };
  } catch {
    return null;
  }
}

export async function fetchGuestProfile(): Promise<string | null> {
  try {
    const res = await fetch(`/api/guest/profile?guestId=${encodeURIComponent(getGuestId())}`, {
      credentials: 'same-origin',
      headers: authHeaders(),
    });
    if (!res.ok) return null;
    const data = (await res.json()) as { guestName?: string | null };
    return data.guestName?.trim() || null;
  } catch {
    return null;
  }
}

export async function saveGuestProfile(guestName: string): Promise<string> {
  const clean = guestName.trim().slice(0, 24);
  const res = await fetch('/api/guest/profile', {
    method: 'POST',
    credentials: 'same-origin',
    headers: authHeaders({ 'Content-Type': 'application/json' }),
    body: JSON.stringify({ guestId: getGuestId(), guestName: clean }),
  });
  if (!res.ok) {
    const body = await res.json().catch(() => ({ error: 'Could not save name' }));
    throw new Error(body.error || 'Could not save name');
  }
  const data = (await res.json()) as { guestName: string };
  return data.guestName;
}

export type OwnerControlAction =
  | { action: 'play_pause' }
  | { action: 'restart' }
  | { action: 'skip' }
  | { action: 'karaoke_toggle'; enabled: boolean }
  | { action: 'vocal_level'; level: number }
  | { action: 'remove_own'; videoId: string; index?: number };

export async function sendOwnerControl(payload: OwnerControlAction): Promise<void> {
  const res = await fetch('/api/guest/owner/control', {
    method: 'POST',
    credentials: 'same-origin',
    headers: authHeaders({ 'Content-Type': 'application/json' }),
    body: JSON.stringify({ ...payload, guestId: getGuestId() }),
  });
  if (!res.ok) {
    const body = await res.json().catch(() => ({ error: 'Action failed' }));
    throw new Error(body.error || 'Action failed');
  }
}

export async function fetchGuestState(): Promise<TvStateSnapshot> {
  const res = await fetch('/api/guest/state');
  if (!res.ok) throw new Error('Failed to load TV state');
  return res.json();
}

export async function fetchSuggestions(
  part?: 'core' | 'radio',
  signal?: AbortSignal,
): Promise<SuggestionsResponse> {
  const params = new URLSearchParams({ guestId: getGuestId() });
  if (part) params.set('part', part);
  const res = await fetch(`/api/guest/suggestions?${params.toString()}`, {
    credentials: 'same-origin',
    headers: authHeaders(),
    signal,
  });
  if (!res.ok) throw new Error('Failed to load suggestions');
  return res.json();
}

export async function fetchSearchSuggestions(
  q: string,
  signal?: AbortSignal,
): Promise<SearchSuggestionsResponse> {
  const res = await fetch(`/api/guest/search/suggest?q=${encodeURIComponent(q)}`, { signal });
  if (!res.ok) return { queries: [], items: [] };
  return res.json();
}

export async function fetchSearch(
  q: string,
  filter: SearchFilter = 'all',
  token?: string | null,
  signal?: AbortSignal,
): Promise<SearchPageResponse> {
  const params = new URLSearchParams({ q, filter });
  if (token) params.set('token', token);
  const res = await fetch(`/api/guest/search?${params.toString()}`, { signal });
  if (!res.ok) throw new Error('Search failed');
  return res.json();
}

export async function fetchBrowse(
  id: string,
  params?: string,
  signal?: AbortSignal,
): Promise<BrowseResponse> {
  const qs = new URLSearchParams({ id });
  if (params) qs.set('params', params);
  const res = await fetch(`/api/guest/browse?${qs.toString()}`, { signal });
  if (!res.ok) throw new Error('Could not open page');
  return res.json();
}

export async function fetchLyrics(
  track: TrackDto,
  signal?: AbortSignal,
): Promise<LyricsResultDto> {
  const qs = new URLSearchParams({
    videoId: track.videoId,
    title: track.title,
    artist: track.artist,
  });
  if (track.durationMs) qs.set('durationMs', String(track.durationMs));
  if (track.album) qs.set('album', track.album);
  if (track.isVideo) qs.set('isVideo', '1');
  const res = await fetch(`/api/guest/lyrics?${qs.toString()}`, { signal });
  if (!res.ok) return { syncType: 'none', lines: [] };
  return res.json();
}

export async function fetchPreview(
  track: TrackDto,
  signal?: AbortSignal,
): Promise<PreviewResponse> {
  const qs = new URLSearchParams({
    videoId: track.videoId,
    title: track.title,
    artist: track.artist,
  });
  if (track.durationMs) qs.set('durationMs', String(track.durationMs));
  if (track.album) qs.set('album', track.album);
  if (track.isVideo) qs.set('isVideo', '1');
  const res = await fetch(`/api/guest/preview?${qs.toString()}`, { signal });
  if (!res.ok) return { preview: null, lyrics: { syncType: 'none', lines: [] } };
  return res.json();
}

export async function enqueueTrack(
  action: 'add' | 'next',
  track: TrackDto,
  guestName: string,
): Promise<void> {
  const endpoint = action === 'next' ? '/api/guest/queue/next' : '/api/guest/queue/add';
  const res = await fetch(endpoint, {
    method: 'POST',
    credentials: 'same-origin',
    headers: authHeaders({ 'Content-Type': 'application/json' }),
    body: JSON.stringify({
      track,
      guestName: guestName.trim() || 'Guest',
      guestId: getGuestId(),
    }),
  });
  if (!res.ok) {
    const body = await res.json().catch(() => ({ error: 'Failed to queue song' }));
    throw new Error(body.error || 'Failed to queue song');
  }
}
