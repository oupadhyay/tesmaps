import { normalizeSecret, parseIpv4 } from "../crypto/cert.ts";
import type { AudioMode, ThemeMode, VideoPreset } from "../protocol/wire.ts";

export const DEFAULT_HOST = "169.254.77.1";
export const DEFAULT_PORT = 4433;
export const DEFAULT_AUDIO_MODE: AudioMode = "hfp";
export const DEFAULT_VIDEO_PRESET: VideoPreset = "1080p60";
export const DEFAULT_THEME_MODE: ThemeMode = "dark";

export const HOST_PRESETS = ["169.254.77.1", "9.9.0.1", "198.18.0.1", "127.0.0.1"] as const;

const STORAGE_KEY = "tesmaps.phase0.settings.v1";

export interface ClientSettings {
  secret: string;
  host: string;
  port: number;
  audioMode: AudioMode;
  videoPreset: VideoPreset;
  theme: ThemeMode;
  telemetryVisible: boolean;
  touchDotsVisible: boolean;
}

export interface FragmentOverrides {
  secret?: string;
  host?: string;
  port?: number;
  audioMode?: AudioMode;
  videoPreset?: VideoPreset;
  theme?: ThemeMode;
  autoConnect?: boolean;
}

export interface StorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
}

export function isValidIpv4(host: string): boolean {
  try {
    parseIpv4(host.trim());
    return true;
  } catch {
    return false;
  }
}

export function isValidPort(port: number): boolean {
  return Number.isInteger(port) && port >= 1 && port <= 65535;
}

/** Removes the pairing code from the address bar and the history. */
export function withoutCode(hash: string): string {
  const params = new URLSearchParams(hash.replace(/^#/, ""));
  params.delete("code");
  params.delete("secret");
  const rest = params.toString();
  return rest ? `#${rest}` : "";
}

/**
 * Parse URL fragment overrides such as:
 *   `#code=TESMAPS1&host=127.0.0.1&port=4433`
 * Fragments are never sent over HTTP and do not bust Service Worker cache keys.
 */
export function parseFragmentOverrides(hash: string): FragmentOverrides {
  const cleaned = hash.startsWith("#") ? hash.slice(1) : hash;
  if (!cleaned.trim()) return {};

  const params = new URLSearchParams(cleaned);
  const out: FragmentOverrides = {};

  const rawCode = params.get("code") ?? params.get("secret");
  if (rawCode) {
    const norm = normalizeSecret(rawCode);
    if (norm.length > 0) out.secret = norm;
  }

  const rawHost = params.get("host") ?? params.get("ip");
  if (rawHost && isValidIpv4(rawHost)) {
    out.host = rawHost.trim();
  }

  const rawPort = params.get("port");
  if (rawPort) {
    const parsedPort = Number(rawPort);
    if (isValidPort(parsedPort)) out.port = parsedPort;
  }

  const rawAudio = params.get("audio");
  if (rawAudio === "hfp" || rawAudio === "web" || rawAudio === "bt") {
    out.audioMode = rawAudio;
  }

  const rawVideo = params.get("video");
  if (rawVideo === "1080p60" || rawVideo === "720p60") {
    out.videoPreset = rawVideo;
  }

  const rawTheme = params.get("theme");
  if (rawTheme === "dark" || rawTheme === "light") {
    out.theme = rawTheme;
  }

  const rawAuto = params.get("autoconnect");
  if (rawAuto === "1" || rawAuto === "true") {
    out.autoConnect = true;
  }

  return out;
}

export function defaultSettings(): ClientSettings {
  return {
    secret: "",
    host: DEFAULT_HOST,
    port: DEFAULT_PORT,
    audioMode: DEFAULT_AUDIO_MODE,
    videoPreset: DEFAULT_VIDEO_PRESET,
    theme: DEFAULT_THEME_MODE,
    telemetryVisible: false,
    touchDotsVisible: false
  };
}

export function loadSettings(
  storage: StorageLike | null,
  hash = ""
): { settings: ClientSettings; fromFragment: boolean } {
  const base = defaultSettings();
  if (storage) {
    try {
      const raw = storage.getItem(STORAGE_KEY);
      if (raw) {
        const parsed = JSON.parse(raw) as Partial<ClientSettings>;
        if (typeof parsed.secret === "string") {
          base.secret = normalizeSecret(parsed.secret);
        }
        if (typeof parsed.host === "string" && isValidIpv4(parsed.host)) {
          base.host = parsed.host.trim();
        }
        if (typeof parsed.port === "number" && isValidPort(parsed.port)) {
          base.port = parsed.port;
        }
        if (parsed.audioMode === "hfp" || parsed.audioMode === "web" || parsed.audioMode === "bt") {
          base.audioMode = parsed.audioMode;
        }
        if (parsed.videoPreset === "1080p60" || parsed.videoPreset === "720p60") {
          base.videoPreset = parsed.videoPreset;
        }
        if (parsed.theme === "dark" || parsed.theme === "light") {
          base.theme = parsed.theme;
        }
        if (typeof parsed.telemetryVisible === "boolean") {
          base.telemetryVisible = parsed.telemetryVisible;
        }
        if (typeof parsed.touchDotsVisible === "boolean") {
          base.touchDotsVisible = parsed.touchDotsVisible;
        }
      }
    } catch {
      // Ignore corrupt localStorage and fall back to defaults
    }
  }

  const overrides = parseFragmentOverrides(hash);
  const fromFragment =
    overrides.secret !== undefined || overrides.host !== undefined || overrides.port !== undefined;

  if (overrides.secret !== undefined) base.secret = overrides.secret;
  if (overrides.host !== undefined) base.host = overrides.host;
  if (overrides.port !== undefined) base.port = overrides.port;
  if (overrides.audioMode !== undefined) base.audioMode = overrides.audioMode;
  if (overrides.videoPreset !== undefined) base.videoPreset = overrides.videoPreset;
  if (overrides.theme !== undefined) base.theme = overrides.theme;

  return { settings: base, fromFragment };
}

export function saveSettings(storage: StorageLike | null, settings: ClientSettings): boolean {
  if (!storage) return false;
  try {
    storage.setItem(STORAGE_KEY, JSON.stringify(settings));
    return true;
  } catch {
    return false;
  }
}

export function buildWebTransportUrl(host: string, port: number): string {
  return `https://${host.trim()}:${port}/wt`;
}
