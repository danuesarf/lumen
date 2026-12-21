// Username + password sign-up. Creates an already-confirmed Supabase user
// with a hidden, undeliverable email (<username>@users.lumen.invalid), so no
// email is ever sent. The app then signs in with signInWithPassword.
import { createClient } from "npm:@supabase/supabase-js@2";

export const EMAIL_DOMAIN = "users.lumen.invalid";
const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};
const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { ...cors, "Content-Type": "application/json" } });

const admin = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, {
  auth: { persistSession: false },
});

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: cors });
  if (req.method !== "POST") return json({ error: "POST only" }, 405);

  let body: { username?: unknown; password?: unknown };
  try { body = await req.json(); } catch { return json({ error: "bad request" }, 400); }
  const username = String(body.username ?? "").trim().toLowerCase();
  const password = String(body.password ?? "");
  if (!/^[a-z0-9_.]{3,24}$/.test(username)) {
    return json({ error: "Username must be 3–24 characters: lowercase letters, numbers, _ or ." }, 400);
  }
  if (password.length < 8 || password.length > 72) return json({ error: "Password must be 8–72 characters" }, 400);
  if (password.toLowerCase().includes(username)) return json({ error: "Password can't contain your username" }, 400);

  // rate limit: 5 sign-ups per IP per hour
  const ip = (req.headers.get("x-forwarded-for") ?? "").split(",")[0].trim() || "unknown";
  const since = new Date(Date.now() - 3600e3).toISOString();
  const { count } = await admin.from("register_attempts").select("id", { count: "exact", head: true })
    .eq("ip", ip).gte("created_at", since);
  if ((count ?? 0) >= 5) return json({ error: "Too many sign-ups from this network. Try again in an hour." }, 429);
  await admin.from("register_attempts").insert({ ip });

  const { data: taken } = await admin.from("profiles").select("user_id").eq("username", username).maybeSingle();
  if (taken) return json({ error: "That username is taken" }, 409);

  const { error } = await admin.auth.admin.createUser({
    email: `${username}@${EMAIL_DOMAIN}`,
    password,
    email_confirm: true,
    user_metadata: { username },
  });
  if (error) {
    const msg = /already|exists|registered|duplicate/i.test(error.message) ? "That username is taken" : error.message;
    return json({ error: msg }, msg === "That username is taken" ? 409 : 400);
  }
  return json({ ok: true, username });
});
