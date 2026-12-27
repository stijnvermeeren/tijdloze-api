import assert from "node:assert/strict";
import { test } from "node:test";
import { advanceCircuit } from "../dist/circuit-state.mjs";

test("opens the circuit immediately when the alarm breaches", () => {
  assert.deepEqual(
    advanceCircuit({ mode: "primary", changedAt: 10 }, "ALARM", 20),
    { mode: "fallback", changedAt: 20 },
  );
});

test("holds on fallback for five minutes and then enters canary", () => {
  const fallback = { mode: "fallback" as const, changedAt: 100 };

  assert.deepEqual(advanceCircuit(fallback, "OK", 300099), fallback);
  assert.deepEqual(
    advanceCircuit(fallback, "OK", 300100),
    { mode: "canary", changedAt: 300100 },
  );
});

test("returns to primary after two healthy minutes in canary", () => {
  const canary = { mode: "canary" as const, changedAt: 100 };

  assert.deepEqual(advanceCircuit(canary, "OK", 120099), canary);
  assert.deepEqual(
    advanceCircuit(canary, "OK", 120100),
    { mode: "primary", changedAt: 120100 },
  );
});

test("reopens the circuit if the alarm breaches during canary", () => {
  assert.deepEqual(
    advanceCircuit({ mode: "canary", changedAt: 100 }, "ALARM", 200),
    { mode: "fallback", changedAt: 200 },
  );
});

test("does not recover while the alarm is not OK", () => {
  const fallback = { mode: "fallback" as const, changedAt: 100 };

  assert.deepEqual(advanceCircuit(fallback, "INSUFFICIENT_DATA", 600100), fallback);
});
