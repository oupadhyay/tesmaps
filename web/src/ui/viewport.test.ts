import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ViewportWatch } from "./viewport.ts";

describe("ViewportWatch", () => {
  const page = { clientWidth: 1920, clientHeight: 1000 };
  const onChange = vi.fn();
  let typing = false;
  let watch: ViewportWatch;

  const resize = (width: number, height: number) => {
    page.clientWidth = width;
    page.clientHeight = height;
    watch.onResize();
  };

  beforeEach(() => {
    vi.useFakeTimers();
    onChange.mockReset();
    typing = false;
    page.clientWidth = 1920;
    page.clientHeight = 1000;
    watch = new ViewportWatch(page, () => typing, onChange);
    watch.take();
  });
  afterEach(() => vi.useRealTimers());

  it("reports once, after the window has settled", () => {
    for (let width = 1900; width >= 1100; width -= 100) {
      resize(width, 1000);
      vi.advanceTimersByTime(100);
    }
    expect(onChange).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1000);
    expect(onChange).toHaveBeenCalledTimes(1);
    expect(watch.take()).toEqual({ width: 1100, height: 1000 });
  });

  it("ignores a window that went back to its old size or is hidden", () => {
    resize(1100, 1000);
    resize(1920, 1000);
    vi.advanceTimersByTime(1000);
    resize(0, 0);
    vi.advanceTimersByTime(1000);
    expect(onChange).not.toHaveBeenCalled();
    expect(watch.take()).toEqual({ width: 1920, height: 1000 });
  });

  it("waits until the on-screen keyboard is gone", () => {
    typing = true;
    resize(1920, 500);
    vi.advanceTimersByTime(5000);
    expect(onChange).not.toHaveBeenCalled();
    typing = false;
    page.clientHeight = 1000;
    vi.advanceTimersByTime(1000);
    expect(onChange).not.toHaveBeenCalled();
  });

  it("includes rounded devicePixelRatio when supplied", () => {
    const withDpr = new ViewportWatch(
      { clientWidth: 968, clientHeight: 756 },
      () => false,
      () => {},
      () => 1.2200000286102295
    );
    expect(withDpr.take()).toEqual({ width: 968, height: 756, dpr: 1.22 });
  });
});
