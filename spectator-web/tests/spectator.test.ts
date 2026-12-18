import test from "node:test";
import assert from "node:assert/strict";
import {
  MAX_BODY_BYTES,
  sanitizeCheerPayload,
  sanitizeTelemetryPayload,
  verifyWriteToken
} from "../lib/spectator-auth.ts";

test("verifyWriteToken allows open access when unset and enforces constant-time bearer check when set", () => {
  assert.equal(verifyWriteToken(null, undefined), true);
  assert.equal(verifyWriteToken(null, "  "), true);

  assert.equal(verifyWriteToken("Bearer secret-123", "secret-123"), true);
  assert.equal(verifyWriteToken("bearer secret-123", "secret-123"), true);
  assert.equal(verifyWriteToken("Bearer wrong", "secret-123"), false);
  assert.equal(verifyWriteToken("Basic secret-123", "secret-123"), false);
  assert.equal(verifyWriteToken(null, "secret-123"), false);
});

test("sanitizeTelemetryPayload rejects invalid payloads and clamps numeric and string bounds", () => {
  const now = 1_750_000_000_000;
  assert.equal(sanitizeTelemetryPayload(null, now), null);
  assert.equal(sanitizeTelemetryPayload([], now), null);
  assert.equal(sanitizeTelemetryPayload("text", now), null);

  const sanitized = sanitizeTelemetryPayload(
    {
      riderName: "  Alice\u0007\nCyclist  ",
      powerWatts: 99999,
      heartRateBpm: -20,
      cadenceRpm: 300,
      speedKmh: 250,
      slopeGradePercent: -90,
      powerZone: 9,
      hrZone: 0,
      lat: 123,
      lon: -200,
      elevationMeters: 15000,
      routeName: "R".repeat(120)
    },
    now
  );

  assert.ok(sanitized);
  assert.equal(sanitized.riderName, "Alice Cyclist");
  assert.equal(sanitized.powerWatts, 2500);
  assert.equal(sanitized.heartRateBpm, 0);
  assert.equal(sanitized.cadenceRpm, 240);
  assert.equal(sanitized.speedKmh, 120);
  assert.equal(sanitized.slopeGradePercent, -35);
  assert.equal(sanitized.powerZone, 5);
  assert.equal(sanitized.hrZone, 1);
  assert.equal(sanitized.lat, 90);
  assert.equal(sanitized.lon, -180);
  assert.equal(sanitized.elevationMeters, 9000);
  assert.equal(sanitized.routeName.length, 80);
  assert.equal(MAX_BODY_BYTES, 16 * 1024);
});

test("sanitizeCheerPayload normalizes sender and message and generates uuid", () => {
  const now = 1_750_000_000_000;
  assert.equal(sanitizeCheerPayload(null, now), null);
  const cheer = sanitizeCheerPayload(
    { sender: "Coach\u0000Sam", message: "  Push\tnow!  " },
    now
  );
  assert.ok(cheer);
  assert.equal(cheer.sender, "Coach Sam");
  assert.equal(cheer.message, "Push now!");
  assert.equal(cheer.timestamp, now);
  assert.match(cheer.id, /^[0-9a-f-]{36}$/i);
});
