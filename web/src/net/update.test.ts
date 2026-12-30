import { describe, expect, it } from "vitest";
import { pageBuild, PageUpdate } from "./update.ts";

const html = (name: string) =>
  `<link rel="preload" href="./assets/overpass-C9.woff2"><script type="module" crossorigin src="./assets/index-${name}.js"></script>` +
  `<link rel="stylesheet" href="./assets/index-css1.css">`;
const build = (name: string) => pageBuild(html(name))!;

function car(own: string, served: () => string) {
  const kept = new Map<string, string>();
  const state = {
    running: own,
    reloads: 0,
    storage: { getItem: (key: string) => kept.get(key) ?? null, setItem: (key: string, value: string) => void kept.set(key, value) } as
      | Pick<Storage, "getItem" | "setItem">
      | null,
    fetchPage: async () => html(served()),
    /** What the reload brings: normally what the phone serves. */
    afterReload: served,
    connect: (phone: string | null) =>
      new PageUpdate({
        own: build(state.running),
        storage: state.storage,
        fetchPage: state.fetchPage,
        reload: () => {
          state.reloads++;
          state.running = state.afterReload();
        }
      }).check(phone === null ? null : build(phone))
  };
  return state;
}

describe("page update", () => {
  it("names a page by its built script and style", () => {
    expect(build("A-_1")).toBe("index-A-_1.js index-css1.css");
    expect(pageBuild('<script type="module" src="/src/main.ts"></script>')).toBeNull();
  });

  it("reloads once for a new version, also after going back to an older one", async () => {
    let phone = "A";
    const page = car("A", () => phone);
    expect(await page.connect(phone)).toBe(false);
    for (const next of ["B", "A", "B"]) {
      phone = next;
      expect(await page.connect(phone)).toBe(true);
      expect(page.running).toBe(next);
      expect(await page.connect(phone)).toBe(false);
    }
    expect(page.reloads).toBe(3);
  });

  it("does not loop when the reload still brings the old page", async () => {
    const page = car("A", () => "B");
    page.afterReload = () => "A";
    for (let i = 0; i < 5; i++) await page.connect("B");
    expect(page.reloads).toBe(1);
  });

  it("waits while the new page cannot be loaded", async () => {
    let served = "A"; // the service worker's copy
    const page = car("A", () => served);
    expect(await page.connect("B")).toBe(false);
    served = "B";
    expect(await page.connect("B")).toBe(true);

    const offline = car("A", () => "B");
    offline.fetchPage = async () => Promise.reject(new TypeError("offline"));
    expect(await offline.connect("B")).toBe(false);
  });

  it("does nothing without storage or without a version from the phone", async () => {
    const page = car("A", () => "B");
    expect(await page.connect(null)).toBe(false);
    page.storage = null;
    expect(await page.connect("B")).toBe(false);
    page.storage = { getItem: () => null, setItem: () => {} };
    expect(await page.connect("B")).toBe(false);
    expect(page.reloads).toBe(0);
  });
});
