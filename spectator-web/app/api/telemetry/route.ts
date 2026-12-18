import { NextRequest, NextResponse } from "next/server";
import {
  MAX_BODY_BYTES,
  sanitizeTelemetryPayload,
  verifyWriteToken
} from "@/lib/spectator-auth";
import {
  readTelemetryState,
  writeTelemetrySample
} from "@/lib/spectator-store";

export const dynamic = "force-dynamic";

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization, User-Agent, X-LazyFit-Device"
};

const NO_STORE_HEADERS = {
  ...CORS_HEADERS,
  "Cache-Control": "no-cache, no-store, must-revalidate"
};

export async function OPTIONS() {
  return new NextResponse(null, {
    status: 204,
    headers: CORS_HEADERS
  });
}

export async function GET() {
  try {
    const now = Date.now();
    const state = await readTelemetryState();
    const isLive =
      state.latestTelemetry != null &&
      now - (state.latestTelemetry.receivedAtMs ?? 0) < 12000;

    return NextResponse.json(
      {
        live: isLive,
        telemetry: state.latestTelemetry,
        history: state.history.slice(-60),
        serverTime: now
      },
      {
        status: 200,
        headers: NO_STORE_HEADERS
      }
    );
  } catch (err: unknown) {
    console.error("GET /api/telemetry failed:", err);
    return NextResponse.json(
      { error: "Failed to read telemetry" },
      { status: 500, headers: NO_STORE_HEADERS }
    );
  }
}

export async function POST(req: NextRequest) {
  if (!verifyWriteToken(req.headers.get("authorization"), process.env.SPECTATOR_WRITE_TOKEN)) {
    return NextResponse.json(
      { error: "Unauthorized" },
      { status: 401, headers: CORS_HEADERS }
    );
  }

  try {
    const rawText = await req.text();
    if (Buffer.byteLength(rawText, "utf8") > MAX_BODY_BYTES) {
      return NextResponse.json(
        { error: "Payload too large" },
        { status: 413, headers: CORS_HEADERS }
      );
    }

    const parsed: unknown = JSON.parse(rawText);
    const now = Date.now();
    const sanitized = sanitizeTelemetryPayload(parsed, now);
    if (!sanitized) {
      return NextResponse.json(
        { error: "Invalid telemetry payload" },
        { status: 400, headers: CORS_HEADERS }
      );
    }

    await writeTelemetrySample(sanitized, now);

    return NextResponse.json(
      {
        ok: true,
        receivedAt: now,
        rider: sanitized.riderName
      },
      {
        status: 200,
        headers: NO_STORE_HEADERS
      }
    );
  } catch (err: unknown) {
    console.error("POST /api/telemetry failed:", err);
    return NextResponse.json(
      { error: "Invalid telemetry payload" },
      { status: 400, headers: CORS_HEADERS }
    );
  }
}
