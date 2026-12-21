# Lumen

Photographer companion for Android: exposure & ND calculator, flash/lighting tools,
white balance (Kelvin, gels, camera WB meter), and **Files**: private cloud storage
with share links, stored on Backblaze B2.

## How it fits together

```
Android app (Kotlin WebView shell + web UI in app/src/main/assets)
   │  sign in: username + password (register function creates a confirmed user)
   │  metadata: Supabase Postgres (row-level security, owner-only)
   │  bytes:    presigned PUT/GET URLs straight to Backblaze B2
   ▼
Supabase edge functions
   drive   (JWT required) upload_init / upload_complete / download_url / share_create / purge
   share   (public)       GET /functions/v1/share/<token> → checks + counts → 302 to a 5-min B2 URL
```

**Who can see what**

| Thing | Rule |
|---|---|
| Folders, files, shares | Only the owner (`owner_id = auth.uid()`), enforced in Postgres RLS |
| Writing file rows | Only the `drive` function (clients may rename/move, never change size/key) |
| Bytes in B2 | Private bucket; access only through presigned URLs that expire (upload 1 h, download 10 min, share 5 min) |
| Share links | 32-char random token, optional expiry + download limit, can be turned off; counted atomically |
| Quota | 5 GB per user by default (`profiles.quota_bytes`) |
| Deleting | Deleting a file or folder queues its B2 objects; the `purge` action removes them |

## Repo layout

```
app/                       Android app (Gradle, Kotlin)
  src/main/assets/         index.html (calculators), drive.js (Files), config.js, vendor/supabase.js
supabase/migrations/       database schema
supabase/functions/        drive, share, _shared/b2.ts
.github/workflows/         android.yml (APK + AAB on every push), supabase.yml (deploy backend)
```

## Builds

Every push to `main` builds a signed release APK and a Play Store bundle (`.aab`):
**Actions → latest run → Artifacts**. Push a tag like `v1.1.0` to also publish a GitHub
Release with the files attached.

Secrets used by CI: `LUMEN_KEYSTORE_B64`, `LUMEN_KEYSTORE_PASSWORD`, `LUMEN_KEY_ALIAS`,
`LUMEN_KEY_PASSWORD` (app signing), and optionally `SUPABASE_ACCESS_TOKEN` +
`SUPABASE_DB_PASSWORD` (backend auto-deploy).

## Backend setup checklist

1. **B2 secrets** (Supabase → Edge Functions → Secrets): `B2_KEY_ID`, `B2_APP_KEY`,
   `B2_BUCKET`, `B2_REGION` (e.g. `us-west-004`), `B2_ENDPOINT` (e.g. `https://s3.us-west-004.backblazeb2.com`).
   Use an application key restricted to this one bucket.
2. **Bucket CORS** so the app can upload directly (rule below).
3. **Auth redirect**: Supabase → Authentication → URL Configuration → add `lumen://auth/callback`.
4. **Email**: Supabase's built-in mailer is rate-limited and meant for testing; add custom SMTP before real users.

B2 CORS rule (S3 API):

```json
[{"corsRuleName":"lumen-app","allowedOrigins":["https://appassets.androidplatform.net"],
  "allowedOperations":["s3_put","s3_get","s3_head"],"allowedHeaders":["*"],
  "exposeHeaders":["ETag"],"maxAgeSeconds":3600}]
```

## Play Store later

- Upload the `.aab` from CI. Enrol in Play App Signing; the CI key becomes your upload key.
- Bump `targetSdk` to whatever Play requires at the time (`app/build.gradle.kts`).
- You'll need a privacy policy URL (camera use, email sign-in, stored files) and the Data safety form.
- 512 px icon: `play-store-icon-512.png`.
