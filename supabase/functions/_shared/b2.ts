// Backblaze B2 through its S3-compatible API, signed with AWS SigV4.
import { AwsClient } from "npm:aws4fetch@1.0.20";

const env = (k: string) => {
  const v = Deno.env.get(k)?.trim(); // tolerate stray spaces/newlines from pasting
  if (!v) throw new Error(`missing secret ${k}`);
  return v;
};

let client: AwsClient | null = null;
function b2() {
  if (!client) {
    client = new AwsClient({
      accessKeyId: env("B2_KEY_ID"),
      secretAccessKey: env("B2_APP_KEY"),
      service: "s3",
      region: env("B2_REGION"), // e.g. us-west-004
    });
  }
  return client;
}

function objectUrl(key: string) {
  const endpoint = env("B2_ENDPOINT").replace(/\/+$/, ""); // e.g. https://s3.us-west-004.backblazeb2.com
  const path = key.split("/").map(encodeURIComponent).join("/");
  return `${endpoint}/${env("B2_BUCKET")}/${path}`;
}

/** Presigned URL that works without any credentials until it expires. */
export async function presign(
  method: "GET" | "PUT",
  key: string,
  expiresSec: number,
  query: Record<string, string> = {},
): Promise<string> {
  const u = new URL(objectUrl(key));
  u.searchParams.set("X-Amz-Expires", String(expiresSec));
  for (const [k, v] of Object.entries(query)) u.searchParams.set(k, v);
  const signed = await b2().sign(u.toString(), { method, aws: { signQuery: true } });
  return signed.url;
}

export async function headObject(key: string): Promise<number | null> {
  const r = await b2().fetch(objectUrl(key), { method: "HEAD" });
  if (r.status === 404) return null;
  if (!r.ok) throw new Error(`B2 HEAD ${r.status}`);
  return Number(r.headers.get("content-length") ?? "-1");
}

export async function deleteObject(key: string): Promise<void> {
  const r = await b2().fetch(objectUrl(key), { method: "DELETE" });
  if (!r.ok && r.status !== 404) throw new Error(`B2 DELETE ${r.status}`);
}

/** RFC 6266 attachment header that survives non-ASCII names. */
export function disposition(name: string, inline = false) {
  const ascii = name.replace(/[^\x20-\x7e]/g, "_").replace(/["\\]/g, "_");
  return `${inline ? "inline" : "attachment"}; filename="${ascii}"; filename*=UTF-8''${encodeURIComponent(name)}`;
}
