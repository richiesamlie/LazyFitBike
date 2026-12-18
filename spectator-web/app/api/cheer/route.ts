import { NextRequest, NextResponse } from "next/server";
import {
  MAX_BODY_BYTES,
  sanitizeCheerPayload,
  verifyWriteToken
} from "@/lib/spectator-auth";
import { appendCheer, readRecentCheers } from "@/lib/spectator-store";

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
    const recent = await readRecentCheers(now);
    return NextResponse.json({ cheers: recent }, { headers: NO_STORE_HEADERS });
  } catch (err: unknown) {
    console.error("GET /api/cheer failed:", err);
    return NextResponse.json(
      { error: "Failed to read cheers" },
      { status: 500, headers: NO_STORE_HEADERS }
    );
  }
}

export async function POST(req: NextRequest) {
  if (!verifyWriteToken(req.headers.get("authorization"), process.env.SPECTATOR_CHEER_TOKEN)) {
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

    const body: unknown = JSON.parse(rawText);
    const cheer = sanitizeCheerPayload(body, Date.now());
    if (!cheer) {
      return NextResponse.json(
        { error: "Failed to send cheer" },
        { status: 400, headers: CORS_HEADERS }
      );
    }

    await appendCheer(cheer);

    return NextResponse.json({ ok: true, cheer }, { headers: NO_STORE_HEADERS });
  } catch (err: unknown) {
    console.error("POST /api/cheer failed:", err);
    return NextResponse.json(
      { error: "Failed to send cheer" },
      { status: 400, headers: CORS_HEADERS }
    );
  }
}
