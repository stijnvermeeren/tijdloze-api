export type RouteMode = "primary" | "fallback" | "canary";

export interface CircuitState {
  mode: RouteMode;
  changedAt: number;
}

const fallbackHoldMs = 5 * 60 * 1000;
const canaryHoldMs = 2 * 60 * 1000;

export function advanceCircuit(
  current: CircuitState,
  alarmState: string | undefined,
  now: number,
): CircuitState {
  if (alarmState === "ALARM" && current.mode !== "fallback") {
    return { mode: "fallback", changedAt: now };
  }

  if (alarmState === "OK" && current.mode === "fallback" && now - current.changedAt >= fallbackHoldMs) {
    return { mode: "canary", changedAt: now };
  }

  if (alarmState === "OK" && current.mode === "canary" && now - current.changedAt >= canaryHoldMs) {
    return { mode: "primary", changedAt: now };
  }

  return current;
}
