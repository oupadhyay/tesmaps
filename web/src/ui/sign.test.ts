import { describe, expect, it } from "vitest";
import { signFor, type SignInput } from "./sign.ts";

function sign(status: Partial<SignInput["status"]>, rest: Partial<SignInput> = {}) {
  return signFor({
    status: { state: "connecting", problem: null, phoneAnswered: true, reconnectAttempt: 0, detail: "detail", ...status },
    hasCode: true,
    hasPicture: false,
    formOpen: false,
    videoError: null,
    ...rest
  });
}

describe("signFor", () => {
  it("asks for the code when there is none", () => {
    expect(sign({ state: "disconnected" }, { hasCode: false })).toMatchObject({ color: "blue", title: "Connect to your phone", form: true });
  });

  it("shows nothing over the picture", () => {
    expect(sign({ state: "connected" }, { hasPicture: true })).toBeNull();
    expect(sign({ state: "connected" })).toMatchObject({ color: "blue", title: "Connecting to your phone" });
  });

  it("stays blue while the page tries the other transport", () => {
    expect(sign({ state: "reconnecting", reconnectAttempt: 1 })).toMatchObject({ color: "blue" });
    expect(sign({ state: "reconnecting", reconnectAttempt: 2 })).toMatchObject({ color: "orange", title: "Can’t reach your phone", button: "Try again" });
    expect(sign({ state: "reconnecting", reconnectAttempt: 1, phoneAnswered: false })).toMatchObject({ color: "orange" });
  });

  it("mentions the code only after the phone rejected it", () => {
    const unreachable = sign({ state: "reconnecting", reconnectAttempt: 3, detail: "check the pairing code" });
    expect(JSON.stringify(unreachable)).not.toMatch(/code/i);
    expect(sign({ state: "error", problem: "rejected" })).toMatchObject({ color: "orange", title: "That code didn’t match", form: true });
  });

  it("does not call a deliberate disconnect a problem", () => {
    expect(sign({ state: "disconnected" })).toMatchObject({ color: "blue", button: "Connect" });
    expect(sign({ state: "disconnected", problem: "replaced" })).toMatchObject({ color: "blue", button: "Use it here" });
  });
});
