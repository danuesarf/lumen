// Public share links: /functions/v1/share/<token>
// No login needed; the unguessable token is the permission. Each visit is
// checked (revoked / expired / download limit) and counted atomically, then
// redirected to a short-lived presigned Backblaze URL.
import { createClient } from "npm:@supabase/supabase-js@2";
import { disposition, presign } from "../_shared/b2.ts";

const admin = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, {
  auth: { persistSession: false },
});
const text = (status: number, msg: string) =>
  new Response(msg + "\n", { status, headers: { "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store" } });

Deno.serve(async (req) => {
  if (req.method !== "GET" && req.method !== "HEAD") return text(405, "Method not allowed");
  const t = new URL(req.url).pathname.split("/").filter(Boolean).pop() ?? "";
  if (!/^[A-Za-z0-9_-]{22,64}$/.test(t)) return text(404, "Link not found.");
  // HEAD (link previews, scanners) must not use up a download
  if (req.method === "HEAD") return new Response(null, { status: 200 });
  const { data, error } = await admin.rpc("claim_share", { p_token: t });
  if (error) { console.error(error); return text(500, "Something went wrong."); }
  const f = data?.[0];
  if (!f) return text(410, "This link has expired, reached its download limit, or was turned off.");
  try {
    const url = await presign("GET", f.b2_key, 300, {
      "response-content-disposition": disposition(f.name),
      "response-content-type": f.mime,
    });
    return new Response(null, { status: 302, headers: { Location: url, "Cache-Control": "no-store", "Referrer-Policy": "no-referrer" } });
  } catch (e) {
    console.error(e);
    return text(503, "Storage is not configured yet.");
  }
});
