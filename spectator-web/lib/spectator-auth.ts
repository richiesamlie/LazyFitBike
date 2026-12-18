import crypto from "node:crypto";

export const MAX_BODY_BYTES = 16 * 1024;

export interface SpectatorTelemetry {
  riderName: string;
  timestampMs: number;
  powerWatts: number;
  heartRateBpm: number;
  cadenceRpm: number;
  speedKmh: number;
  distanceKm: number;
  slopeGradePercent: number;
  normalizedPowerWatts: number;
  powerZone: number;
  hrZone: number;
  caloriesKcal: number;
  routeName: string;
  lat: number;
  lon: number;
  elevationMeters: number;
  workoutActive: boolean;
  workoutName: string;
  workoutStepName: string;
  workoutTargetWatts: number;
  workoutRemainingSec: number;
  receivedAtMs?: number;
}

export interface TelemetryHistoryPoint {
  time: number;
  watts: number;
  bpm: number;
  speed: number;
  ele: number;
}

export interface TelemetryStoreState {
  latestTelemetry: SpectatorTelemetry | null;
  history: TelemetryHistoryPoint[];
}

export interface SpectatorCheer {
  id: string;
  sender: string;
  message: string;
  timestamp: number;
}

export function verifyWriteToken(
  authHeader: string | null,
  expectedToken: string | undefined
): boolean {
  const expected = expectedToken?.trim();
  if (!expected) {
    return true;
  }
  if (!authHeader) {
    return false;
  }
  const match = /^bearer\s+(.+)$/i.exec(authHeader.trim());
  if (!match) {
    return false;
  }
  const provided = match[1].trim();
  if (!provided) {
    return false;
  }
  const expectedDigest = crypto.createHash("sha256").update(expected, "utf8").digest();
  const providedDigest = crypto.createHash("sha256").update(provided, "utf8").digest();
  return crypto.timingSafeEqual(expectedDigest, providedDigest);
}

function clampFinite(
  value: unknown,
  min: number,
  max: number,
  fallback = 0
): number {
  if (typeof value !== "number" || !Number.isFinite(value)) {
    return fallback;
  }
  return Math.min(max, Math.max(min, value));
}

function cleanString(
  value: unknown,
  maxLen: number,
  fallback: string
): string {
  if (typeof value !== "string") {
    return fallback;
  }
  const cleaned = value
    .replace(/[\u0000-\u001F\u007F]+/g, " ")
    .trim()
    .slice(0, maxLen);
  return cleaned.length > 0 ? cleaned : fallback;
}

export function sanitizeTelemetryPayload(
  raw: unknown,
  nowMs: number
): SpectatorTelemetry | null {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    return null;
  }
  const obj = raw as Record<string, unknown>;

  return {
    riderName: cleanString(obj.riderName, 64, "LazyFit Cyclist"),
    timestampMs: Math.round(clampFinite(obj.timestampMs, 0, nowMs + 86_400_000, nowMs)),
    powerWatts: Math.round(clampFinite(obj.powerWatts, 0, 2500, 0)),
    heartRateBpm: Math.round(clampFinite(obj.heartRateBpm, 0, 240, 0)),
    cadenceRpm: Math.round(clampFinite(obj.cadenceRpm, 0, 240, 0)),
    speedKmh: clampFinite(obj.speedKmh, 0, 120, 0),
    distanceKm: clampFinite(obj.distanceKm, 0, 10000, 0),
    slopeGradePercent: clampFinite(obj.slopeGradePercent, -35, 35, 0),
    normalizedPowerWatts: Math.round(clampFinite(obj.normalizedPowerWatts, 0, 2500, 0)),
    powerZone: Math.round(clampFinite(obj.powerZone, 1, 5, 1)),
    hrZone: Math.round(clampFinite(obj.hrZone, 1, 5, 1)),
    caloriesKcal: Math.round(clampFinite(obj.caloriesKcal, 0, 50000, 0)),
    routeName: cleanString(obj.routeName, 80, "Unnamed Route"),
    lat: clampFinite(obj.lat, -90, 90, 0),
    lon: clampFinite(obj.lon, -180, 180, 0),
    elevationMeters: clampFinite(obj.elevationMeters, -500, 9000, 0),
    workoutActive: Boolean(obj.workoutActive),
    workoutName: cleanString(obj.workoutName, 80, ""),
    workoutStepName: cleanString(obj.workoutStepName, 80, ""),
    workoutTargetWatts: Math.round(clampFinite(obj.workoutTargetWatts, 0, 2500, 0)),
    workoutRemainingSec: Math.round(clampFinite(obj.workoutRemainingSec, 0, 86400, 0))
  };
}

export function sanitizeCheerPayload(
  raw: unknown,
  nowMs: number
): SpectatorCheer | null {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    return null;
  }
  const obj = raw as Record<string, unknown>;
  return {
    id: crypto.randomUUID(),
    sender: cleanString(obj.sender, 40, "Spectator"),
    message: cleanString(obj.message, 120, "Ride On!"),
    timestamp: nowMs
  };
}
