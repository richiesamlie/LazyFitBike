import { getCache } from "@vercel/functions";
import type {
  SpectatorCheer,
  SpectatorTelemetry,
  TelemetryHistoryPoint,
  TelemetryStoreState
} from "./spectator-auth";

export type {
  SpectatorCheer,
  SpectatorTelemetry,
  TelemetryHistoryPoint,
  TelemetryStoreState
};

const TELEMETRY_KEY = "lazyfitbike:telemetry:state";
const CHEERS_KEY = "lazyfitbike:cheers:active";
const TELEMETRY_TTL_SECONDS = 3600;
const CHEERS_TTL_SECONDS = 120;
const MAX_HISTORY_POINTS = 300;
const MAX_ACTIVE_CHEERS = 50;
const CHEER_WINDOW_MS = 30000;

interface FallbackMemoryStore {
  telemetryState: TelemetryStoreState | null;
  cheers: SpectatorCheer[];
}

const globalStore = globalThis as typeof globalThis & {
  __lazyfitSpectatorStore?: FallbackMemoryStore;
};

function getFallbackStore(): FallbackMemoryStore {
  if (!globalStore.__lazyfitSpectatorStore) {
    globalStore.__lazyfitSpectatorStore = {
      telemetryState: null,
      cheers: []
    };
  }
  return globalStore.__lazyfitSpectatorStore;
}

function getUpstashConfig(): { url: string; token: string } | null {
  const url = process.env.UPSTASH_REDIS_REST_URL?.trim();
  const token = process.env.UPSTASH_REDIS_REST_TOKEN?.trim();
  if (!url || !token) return null;
  return { url: url.replace(/\/+$/, ""), token };
}

async function upstashCommand<T>(
  cfg: { url: string; token: string },
  command: string[]
): Promise<T> {
  const res = await fetch(cfg.url, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${cfg.token}`,
      "Content-Type": "application/json"
    },
    body: JSON.stringify(command),
    cache: "no-store"
  });
  if (!res.ok) {
    throw new Error(`Upstash HTTP ${res.status}`);
  }
  const json = (await res.json()) as { result?: T; error?: string };
  if (json.error) {
    throw new Error(`Upstash error: ${json.error}`);
  }
  return (json.result ?? null) as T;
}

async function backendGet<T>(key: string): Promise<{ ok: true; value: T | null } | { ok: false }> {
  const upstash = getUpstashConfig();
  if (upstash) {
    try {
      const raw = await upstashCommand<string | null>(upstash, ["GET", key]);
      if (!raw) return { ok: true, value: null };
      return { ok: true, value: JSON.parse(raw) as T };
    } catch (err) {
      console.error("Failed to read from Upstash Redis:", err);
      return { ok: false };
    }
  }

  try {
    const cached = (await getCache({ namespace: "lazyfitbike-spectator" }).get(key)) as T | null;
    return { ok: true, value: cached ?? null };
  } catch (err) {
    console.error("Failed to read from Vercel Runtime Cache:", err);
    return { ok: false };
  }
}

async function backendSet(key: string, value: unknown, ttlSeconds: number, name: string): Promise<void> {
  const upstash = getUpstashConfig();
  if (upstash) {
    await upstashCommand(upstash, ["SET", key, JSON.stringify(value), "EX", String(ttlSeconds)]);
    return;
  }

  await getCache({ namespace: "lazyfitbike-spectator" }).set(key, value, {
    ttl: ttlSeconds,
    name
  });
}

export async function readTelemetryState(): Promise<TelemetryStoreState> {
  const result = await backendGet<TelemetryStoreState>(TELEMETRY_KEY);
  if (result.ok) {
    if (result.value && typeof result.value === "object") {
      return {
        latestTelemetry: result.value.latestTelemetry ?? null,
        history: Array.isArray(result.value.history) ? result.value.history : []
      };
    }
    return { latestTelemetry: null, history: [] };
  }

  return getFallbackStore().telemetryState ?? { latestTelemetry: null, history: [] };
}

export async function writeTelemetrySample(
  packet: SpectatorTelemetry,
  nowMs: number
): Promise<TelemetryStoreState> {
  const existing = await readTelemetryState();
  const nextHistory = [
    ...existing.history,
    {
      time: nowMs,
      watts: Number.isFinite(packet.powerWatts) ? packet.powerWatts : 0,
      bpm: Number.isFinite(packet.heartRateBpm) ? packet.heartRateBpm : 0,
      speed: Number.isFinite(packet.speedKmh) ? packet.speedKmh : 0,
      ele: Number.isFinite(packet.elevationMeters) ? packet.elevationMeters : 0
    }
  ].slice(-MAX_HISTORY_POINTS);

  const nextState: TelemetryStoreState = {
    latestTelemetry: {
      ...packet,
      receivedAtMs: nowMs
    },
    history: nextHistory
  };

  getFallbackStore().telemetryState = nextState;

  try {
    await backendSet(TELEMETRY_KEY, nextState, TELEMETRY_TTL_SECONDS, "telemetry-state");
  } catch (err) {
    console.error("Failed to write telemetry to cache backend:", err);
  }

  return nextState;
}

export async function readRecentCheers(nowMs: number): Promise<SpectatorCheer[]> {
  const result = await backendGet<SpectatorCheer[]>(CHEERS_KEY);
  const source = result.ok
    ? (Array.isArray(result.value) ? result.value : [])
    : getFallbackStore().cheers;
  return source.filter((c) => nowMs - c.timestamp < CHEER_WINDOW_MS);
}

export async function appendCheer(cheer: SpectatorCheer): Promise<SpectatorCheer[]> {
  const recent = await readRecentCheers(cheer.timestamp);
  const nextCheers = [...recent, cheer].slice(-MAX_ACTIVE_CHEERS);
  getFallbackStore().cheers = nextCheers;

  try {
    await backendSet(CHEERS_KEY, nextCheers, CHEERS_TTL_SECONDS, "active-cheers");
  } catch (err) {
    console.error("Failed to write cheers to cache backend:", err);
  }

  return nextCheers;
}
