import { describe, expect, it } from "vitest";
import {
  buildWebTransportUrl,
  DEFAULT_HOST,
  DEFAULT_PORT,
  loadSettings,
  parseFragmentOverrides,
  saveSettings,
  withoutCode,
  type StorageLike
} from "./storage.ts";

function makeMemoryStorage(): StorageLike {
  const map = new Map<string, string>();
  return {
    getItem: (k) => map.get(k) ?? null,
    setItem: (k, v) => {
      map.set(k, v);
    }
  };
}

describe("settings persistence and URL fragment overrides", () => {
  it("parses #code=XXXX&host=127.0.0.1&port=4433 cleanly", () => {
    const parsed = parseFragmentOverrides("#code=tes-maps1&host=127.0.0.1&port=4433&audio=web");
    expect(parsed).toEqual({
      secret: "TESMAPS1",
      host: "127.0.0.1",
      port: 4433,
      audioMode: "web"
    });
  });

  it("ignores invalid host or port in URL fragment", () => {
    const parsed = parseFragmentOverrides("#code=ABCD1234&host=not-an-ip&port=99999");
    expect(parsed).toEqual({ secret: "ABCD1234" });
  });

  it("persists to storage and applies fragment overrides on top", () => {
    const storage = makeMemoryStorage();
    const initial = loadSettings(storage, "");
    expect(initial.settings.host).toBe(DEFAULT_HOST);
    expect(initial.settings.port).toBe(DEFAULT_PORT);
    expect(initial.settings.secret).toBe("");

    saveSettings(storage, {
      ...initial.settings,
      secret: "MYCODE99",
      host: "169.254.77.1",
      port: 4433,
      videoPreset: "720p60"
    });

    const reloaded = loadSettings(storage, "");
    expect(reloaded.settings.secret).toBe("MYCODE99");
    expect(reloaded.settings.videoPreset).toBe("720p60");

    const overridden = loadSettings(storage, "#code=TESMAPS1&host=127.0.0.1");
    expect(overridden.fromFragment).toBe(true);
    expect(overridden.settings.secret).toBe("TESMAPS1");
    expect(overridden.settings.host).toBe("127.0.0.1");
    expect(overridden.settings.videoPreset).toBe("720p60");
    expect(buildWebTransportUrl(overridden.settings.host, overridden.settings.port)).toBe(
      "https://127.0.0.1:4433/wt"
    );
  });

  it("removes only the pairing code from the address", () => {
    expect(withoutCode("#code=TESMAPS1&host=127.0.0.1")).toBe("#host=127.0.0.1");
    expect(withoutCode("#code=TESMAPS1")).toBe("");
    expect(withoutCode("#secret=TESMAPS1&code=X")).toBe("");
  });

  it("persists and parses the 720p30 thermal preset", () => {
    const storage = makeMemoryStorage();
    const parsed = parseFragmentOverrides("#video=720p30");
    expect(parsed.videoPreset).toBe("720p30");

    const loaded = loadSettings(storage, "#video=720p30");
    expect(loaded.settings.videoPreset).toBe("720p30");
    saveSettings(storage, loaded.settings);
    expect(loadSettings(storage, "").settings.videoPreset).toBe("720p30");
  });
});
