/** Names of the built files that a page loads. They contain a hash of the content, so they serve as its version. */
export function pageBuild(html: string): string | null {
  const names = new Set(Array.from(html.matchAll(/assets\/(index-[\w-]+\.(?:js|css))/g), (match) => match[1]!));
  return names.size > 0 ? [...names].sort().join(" ") : null;
}

interface PageUpdateParts {
  /** Version of the running page. Null in the dev server. */
  readonly own: string | null;
  readonly storage: Pick<Storage, "getItem" | "setItem"> | null;
  readonly fetchPage: () => Promise<string>;
  readonly reload: () => void;
}

const STORAGE_KEY = "tesmaps.reloadedFor";

/** Reloads the page after an update of the phone app, because the car can keep an open page for days. */
export class PageUpdate {
  private readonly parts: PageUpdateParts;

  constructor(parts: PageUpdateParts) {
    this.parts = parts;
  }

  /**
   * [phoneBuild] is the page that the phone serves now. Returns true if the page is about to reload.
   *
   * Each version gets one reload, noted in the storage first. So a reload that still brings the old page cannot
   * repeat, and without storage there is none.
   */
  async check(phoneBuild: string | null): Promise<boolean> {
    const { own, storage, fetchPage, reload } = this.parts;
    if (!own || !phoneBuild || own === phoneBuild || !storage) return false;
    try {
      if (storage.getItem(STORAGE_KEY) === phoneBuild) return false;
      // On a bad link the service worker answers with the old page. Then this is not the time to reload.
      if (pageBuild(await fetchPage()) !== phoneBuild) return false;
      storage.setItem(STORAGE_KEY, phoneBuild);
      if (storage.getItem(STORAGE_KEY) !== phoneBuild) return false;
    } catch {
      return false;
    }
    reload();
    return true;
  }
}
