// Lumen Drive API. Every action needs a signed-in user (JWT checked by the
// gateway and again here); ownership is enforced on every row we touch.
import { createClient } from "npm:@supabase/supabase-js@2";
import { deleteObject, disposition, headObject, presign } from "../_shared/b2.ts";

const MAX_FILE = 2 * 1024 ** 3; // 2 GB per file (single presigned PUT)
const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};
const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { ...cors, "Content-Type": "application/json" } });
const fail = (status: number, error: string) => json({ error }, status);

const admin = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, {
  auth: { persistSession: false },
});
const isUuid = (v: unknown): v is string =>
  typeof v === "string" && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(v);

function token(bytes = 24) {
  const b = crypto.getRandomValues(new Uint8Array(bytes));
  return btoa(String.fromCharCode(...b)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

async function purge(uid: string) {
  // drop uploads that never finished, then delete queued B2 objects
  await admin.from("files").delete().eq("owner_id", uid).eq("status", "pending")
    .lt("created_at", new Date(Date.now() - 6 * 3600e3).toISOString());
  const { data } = await admin.from("purge_queue").select("id, b2_key").eq("owner_id", uid).limit(200);
  for (const row of data ?? []) {
    try {
      await deleteObject(row.b2_key);
      await admin.from("purge_queue").delete().eq("id", row.id);
    } catch (_) { /* retried next time */ }
  }
  return (data ?? []).length;
}

async function ownFile(uid: string, id: unknown, status?: string) {
  if (!isUuid(id)) return null;
  let q = admin.from("files").select("*").eq("id", id).eq("owner_id", uid);
  if (status) q = q.eq("status", status);
  const { data } = await q.maybeSingle();
  return data;
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return fail(405, "POST only");

  const jwt = (req.headers.get("Authorization") ?? "").replace(/^Bearer\s+/i, "");
  const { data: auth, error: authErr } = await admin.auth.getUser(jwt);
  if (authErr || !auth?.user) return fail(401, "not signed in");
  const uid = auth.user.id;

  let body: Record<string, unknown>;
  try { body = await req.json(); } catch { return fail(400, "bad json"); }

  try {
    switch (body.action) {
      case "upload_init": {
        const name = String(body.name ?? "").trim().slice(0, 255);
        const size = Number(body.size);
        const mime = String(body.mime || "application/octet-stream").slice(0, 127);
        const folder = body.folder_id ?? null;
        if (!name) return fail(400, "name required");
        if (!Number.isFinite(size) || size < 0 || size > MAX_FILE) return fail(400, "file too large (max 2 GB)");
        if (folder !== null && !isUuid(folder)) return fail(400, "bad folder");
        const [{ data: prof }, { data: files }] = await Promise.all([
          admin.from("profiles").select("quota_bytes").eq("user_id", uid).maybeSingle(),
          admin.from("files").select("size_bytes").eq("owner_id", uid),
        ]);
        const used = (files ?? []).reduce((a, f) => a + Number(f.size_bytes), 0);
        const quota = Number(prof?.quota_bytes ?? 5 * 1024 ** 3);
        if (used + size > quota) return fail(413, "storage full");
        const id = crypto.randomUUID();
        const key = `u/${uid}/${id}`;
        const { error } = await admin.from("files").insert({
          id, owner_id: uid, folder_id: folder, name, size_bytes: size, mime, b2_key: key, status: "pending",
        });
        if (error) return fail(400, error.message);
        const url = await presign("PUT", key, 3600);
        return json({ file_id: id, url, headers: { "Content-Type": mime } });
      }

      case "upload_complete": {
        const f = await ownFile(uid, body.file_id, "pending");
        if (!f) return fail(404, "upload not found");
        const len = await headObject(f.b2_key);
        if (len === null || len !== Number(f.size_bytes)) {
          await admin.from("files").delete().eq("id", f.id); // trigger queues B2 cleanup
          await purge(uid);
          return fail(409, "upload incomplete");
        }
        await admin.from("files").update({ status: "ready" }).eq("id", f.id);
        return json({ ok: true });
      }

      case "download_url": {
        const f = await ownFile(uid, body.file_id, "ready");
        if (!f) return fail(404, "file not found");
        const url = await presign("GET", f.b2_key, 600, {
          "response-content-disposition": disposition(f.name, body.inline === true),
          "response-content-type": f.mime,
        });
        return json({ url, name: f.name, mime: f.mime });
      }

      case "share_create": {
        const f = await ownFile(uid, body.file_id, "ready");
        if (!f) return fail(404, "file not found");
        const hours = body.expires_hours == null ? null : Number(body.expires_hours);
        const max = body.max_downloads == null ? null : Number(body.max_downloads);
        if (hours !== null && !(hours > 0 && hours <= 24 * 365)) return fail(400, "bad expiry");
        if (max !== null && !(Number.isInteger(max) && max > 0 && max <= 100000)) return fail(400, "bad limit");
        const t = token();
        const { data, error } = await admin.from("shares").insert({
          file_id: f.id, owner_id: uid, token: t,
          expires_at: hours === null ? null : new Date(Date.now() + hours * 3600e3).toISOString(),
          max_downloads: max,
        }).select("id, expires_at, max_downloads").single();
        if (error) return fail(400, error.message);
        const url = `${Deno.env.get("SUPABASE_URL")}/functions/v1/share/${t}`;
        return json({ ...data, url });
      }

      case "purge":
        return json({ purged: await purge(uid) });

      default:
        return fail(400, "unknown action");
    }
  } catch (e) {
    console.error(e);
    return fail(500, e instanceof Error && e.message.startsWith("missing secret") ? "storage not configured" : "server error");
  }
});
