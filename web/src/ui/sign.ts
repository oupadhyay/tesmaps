import type { TransportStatusInfo } from "../net/transport.ts";

export interface Sign {
  readonly color: "blue" | "orange";
  readonly title: string;
  readonly text: string;
  /** Null while the page works by itself. */
  readonly button: "Connect" | "Try again" | "Use it here" | null;
  readonly form: boolean;
}

export interface SignInput {
  readonly status: Pick<TransportStatusInfo, "state" | "problem" | "phoneAnswered" | "reconnectAttempt" | "detail">;
  readonly hasCode: boolean;
  readonly hasPicture: boolean;
  /** The user opened the form from another sign. */
  readonly formOpen: boolean;
  readonly videoError: string | null;
}

const PAIR: Sign = {
  color: "blue",
  title: "Connect to your phone",
  text: "Open tesmaps on the phone and start it. Then type the code from its screen.",
  button: null,
  form: true
};

/** What to show in place of the picture, or null while Android Auto is on the screen. */
export function signFor({ status, hasCode, hasPicture, formOpen, videoError }: SignInput): Sign | null {
  if (status.problem === "rejected") {
    return {
      color: "orange",
      title: "That code didn\u2019t match",
      text: "Type the code that tesmaps shows on the phone now.",
      button: null,
      form: true
    };
  }
  if (!hasCode || formOpen) return PAIR;
  if (status.state === "connected") {
    if (hasPicture) return null;
    if (videoError !== null) return problem("The picture doesn\u2019t work", videoError);
    return connecting("Android Auto is starting.");
  }
  if (status.problem === "replaced") {
    return { color: "blue", title: "Android Auto is open in another browser", text: "", button: "Use it here", form: false };
  }
  if (status.state === "error") return problem("Can\u2019t connect", status.detail);
  if (status.state === "disconnected") {
    return { color: "blue", title: "Disconnected", text: "", button: "Connect", form: false };
  }
  // The first retry uses the other transport, so one failure says little while the phone still answers.
  if (status.reconnectAttempt >= (status.phoneAnswered ? 2 : 1)) {
    return problem(
      "Can\u2019t reach your phone",
      "Check that tesmaps is started and the car is on the phone\u2019s hotspot."
    );
  }
  return connecting("");
}

function connecting(text: string): Sign {
  return { color: "blue", title: "Connecting to your phone", text, button: null, form: false };
}

function problem(title: string, text: string): Sign {
  return { color: "orange", title, text, button: "Try again", form: false };
}
