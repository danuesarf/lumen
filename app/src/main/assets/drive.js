/* Lumen Drive: magic-link sign-in + personal storage on Backblaze B2 via Supabase. */
"use strict";
(function () {
  const CFG = window.LUMEN_CONFIG;
  const $ = (id) => document.getElementById(id);
  const esc = (s) => String(s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  const native = window.LumenNative || null;
  const sb = window.supabase.createClient(CFG.url, CFG.key, {
    auth: { flowType: "pkce", detectSessionInUrl: false, persistSession: true, autoRefreshToken: true },
  });
  window.lumenSupabase = sb;

  let user = null, folderId = null, crumbs = [{ id: null, name: "My files" }], items = { folders: [], files: [] }, searchQ = "";

  /* ---------- helpers ---------- */
  const fmtSize = (b) => { b = Number(b); if (b < 1024) return b + " B"; const u = ["KB", "MB", "GB", "TB"]; let i = -1; do { b /= 1024; i++; } while (b >= 1024 && i < 3); return (b < 10 ? b.toFixed(1) : Math.round(b)) + " " + u[i]; };
  const fmtDate = (d) => new Date(d).toLocaleDateString(undefined, { day: "numeric", month: "short", year: "numeric" });
  const kind = (m, n) => /\.(cr2|cr3|nef|arw|raf|dng|orf|rw2)$/i.test(n) ? "raw" : m.startsWith("image/") ? "img" : m.startsWith("video/") ? "vid" : m.startsWith("audio/") ? "aud" : m === "application/pdf" ? "pdf" : /\.(zip|rar|7z|tar|gz)$/i.test(n) ? "zip" : /\.(cr2|cr3|nef|arw|raf|dng|orf|rw2)$/i.test(n) ? "raw" : "doc";
  const ICON = { img: "🖼", vid: "🎞", aud: "🎵", pdf: "📕", zip: "🗜", raw: "📷", doc: "📄", folder: "📁" };
  function toast(msg, bad) { const t = $("dvToast"); t.textContent = msg; t.className = "dv-toast on" + (bad ? " bad" : ""); clearTimeout(toast.t); toast.t = setTimeout(() => (t.className = "dv-toast"), 2600); }
  async function api(action, body = {}) {
    const { data, error } = await sb.functions.invoke("drive", { body: { action, ...body } });
    if (error) { let msg = error.message; try { msg = (await error.context.json()).error || msg; } catch (_) {} throw new Error(msg); }
    return data;
  }
  function sheet(html) { $("dvSheetBody").innerHTML = html; $("dvSheet").classList.add("on"); }
  function closeSheet() { $("dvSheet").classList.remove("on"); $("dvSheetBody").innerHTML = ""; }
  $("dvSheet").addEventListener("click", (e) => { if (e.target.id === "dvSheet") closeSheet(); });
  async function copy(text) { try { await navigator.clipboard.writeText(text); toast("Link copied"); } catch (_) { if (native) native.share(text, "Share link"); } }

  /* ---------- auth ---------- */
  function render() {
    $("dvOut").style.display = user ? "none" : "block";
    $("dvIn").style.display = user ? "block" : "none";
    if (user) { $("dvWho").textContent = "@" + ((user.user_metadata && user.user_metadata.username) || user.email); load(); }
  }
  sb.auth.onAuthStateChange((_e, session) => { const was = user && user.id; user = session ? session.user : null; if ((user && user.id) !== was) render(); });
  sb.auth.getSession().then(({ data }) => { user = data.session ? data.session.user : null; render(); });

  const EMAIL_DOMAIN = "users.lumen.invalid";
  let mode = "in";
  $("dvMode").querySelectorAll("button").forEach((b) => (b.onclick = () => {
    mode = b.dataset.v;
    $("dvMode").querySelectorAll("button").forEach((x) => x.classList.toggle("on", x === b));
    const up = mode === "up";
    $("dvConfirmWrap").style.display = up ? "block" : "none";
    $("dvRules").style.display = up ? "block" : "none";
    $("dvGo").textContent = up ? "Create account" : "Sign in";
    $("dvPass").autocomplete = up ? "new-password" : "current-password";
  }));
  $("dvShow").onclick = () => {
    const show = $("dvPass").type === "password";
    $("dvPass").type = $("dvPass2").type = show ? "text" : "password";
    $("dvShow").textContent = show ? "Hide" : "Show";
  };
  $("dvPass").addEventListener("keydown", (e) => { if (e.key === "Enter" && mode === "in") $("dvGo").click(); });
  $("dvGo").onclick = async () => {
    const name = $("dvUser").value.trim().toLowerCase(), pass = $("dvPass").value;
    if (!name || !pass) return toast("Enter a username and password", true);
    const btn = $("dvGo"), label = btn.textContent; btn.disabled = true; btn.textContent = mode === "up" ? "Creating…" : "Signing in…";
    try {
      if (mode === "up") {
        if (!/^[a-z0-9_.]{3,24}$/.test(name)) throw new Error("Username: 3–24 characters, lowercase letters, numbers, _ or .");
        if (pass.length < 8) throw new Error("Password must be at least 8 characters");
        if (pass !== $("dvPass2").value) throw new Error("Passwords don't match");
        const { error } = await sb.functions.invoke("register", { body: { username: name, password: pass } });
        if (error) { let msg = error.message; try { msg = (await error.context.json()).error || msg; } catch (_) {} throw new Error(msg); }
      }
      const email = name.includes("@") ? name : name + "@" + EMAIL_DOMAIN;
      const { error } = await sb.auth.signInWithPassword({ email, password: pass });
      if (error) throw new Error(/invalid login/i.test(error.message) ? "Wrong username or password" : error.message);
      $("dvPass").value = $("dvPass2").value = "";
      toast(mode === "up" ? "Account created" : "Signed in");
    } catch (e) { toast(e.message, true); }
    btn.disabled = false; btn.textContent = label;
  };
  // called by the Android app when the magic link opens lumen://auth/callback?code=...
  window.lumenAuthCallback = async (link) => {
    try {
      const u = new URL(link);
      const params = new URLSearchParams(u.search || u.hash.replace(/^#/, "?"));
      if (params.get("error_description")) return toast(params.get("error_description"), true);
      const code = params.get("code");
      if (!code) return;
      document.querySelector('nav button[data-t="t-drive"]').click();
      const { error } = await sb.auth.exchangeCodeForSession(code);
      if (error) toast(error.message.includes("verifier") ? "Open the link on the same phone you requested it from." : error.message, true);
      else toast("Signed in");
    } catch (e) { toast(String(e.message || e), true); }
  };
  if (native && native.takePendingAuth) { const p = native.takePendingAuth(); if (p) window.lumenAuthCallback(p); }
  $("dvSignOut").onclick = async () => { await sb.auth.signOut(); folderId = null; crumbs = [crumbs[0]]; toast("Signed out"); };

  /* ---------- listing ---------- */
  async function load() {
    if (!user) return;
    let fq = sb.from("folders").select("id,name,updated_at").order("name");
    let iq = sb.from("files").select("id,name,size_bytes,mime,created_at,folder_id").eq("status", "ready").order("name");
    if (searchQ) { const like = "%" + searchQ.replace(/[%_]/g, "\\$&") + "%"; fq = fq.ilike("name", like); iq = iq.ilike("name", like).limit(200); }
    else { fq = folderId ? fq.eq("parent_id", folderId) : fq.is("parent_id", null); iq = folderId ? iq.eq("folder_id", folderId) : iq.is("folder_id", null); }
    const [f, i, u] = await Promise.all([fq, iq, sb.rpc("my_usage")]);
    if (f.error || i.error) return toast((f.error || i.error).message, true);
    items = { folders: f.data, files: i.data };
    if (u.data && u.data[0]) { const { used_bytes, quota_bytes } = u.data[0]; $("dvQuota").style.width = Math.min(100, used_bytes / quota_bytes * 100) + "%"; $("dvQuotaTxt").textContent = fmtSize(used_bytes) + " of " + fmtSize(quota_bytes); }
    paint();
  }
  function paint() {
    $("dvCrumbs").innerHTML = searchQ ? '<span>Results for “' + esc(searchQ) + '”</span>' :
      crumbs.map((c, i) => i === crumbs.length - 1 ? "<span>" + esc(c.name) + "</span>" : '<a data-i="' + i + '">' + esc(c.name) + "</a> ›").join(" ");
    [...$("dvCrumbs").querySelectorAll("a")].forEach((a) => (a.onclick = () => { crumbs = crumbs.slice(0, Number(a.dataset.i) + 1); folderId = crumbs[crumbs.length - 1].id; load(); }));
    const rows = [];
    for (const f of items.folders) rows.push('<div class="dv-row" data-f="' + f.id + '"><div class="dv-ic">' + ICON.folder + '</div><div class="dv-nm"><b>' + esc(f.name) + '</b><small>Folder</small></div><button class="dv-more" data-fm="' + f.id + '">⋮</button></div>');
    for (const f of items.files) rows.push('<div class="dv-row" data-i="' + f.id + '"><div class="dv-ic">' + ICON[kind(f.mime, f.name)] + '</div><div class="dv-nm"><b>' + esc(f.name) + "</b><small>" + fmtSize(f.size_bytes) + " · " + fmtDate(f.created_at) + '</small></div><button class="dv-more" data-im="' + f.id + '">⋮</button></div>');
    $("dvList").innerHTML = rows.join("") || '<div class="dv-empty">' + (searchQ ? "Nothing matches." : "This folder is empty.<br>Tap <b>Upload</b> to add photos, RAWs or anything else.") + "</div>";
    $("dvList").querySelectorAll(".dv-row").forEach((r) => (r.onclick = (e) => {
      if (e.target.closest(".dv-more")) return;
      if (r.dataset.f) { const f = items.folders.find((x) => x.id === r.dataset.f); searchQ = ""; $("dvSearch").value = ""; folderId = f.id; crumbs.push({ id: f.id, name: f.name }); load(); }
      else fileMenu(items.files.find((x) => x.id === r.dataset.i));
    }));
    $("dvList").querySelectorAll("[data-fm]").forEach((b) => (b.onclick = () => folderMenu(items.folders.find((x) => x.id === b.dataset.fm))));
    $("dvList").querySelectorAll("[data-im]").forEach((b) => (b.onclick = () => fileMenu(items.files.find((x) => x.id === b.dataset.im))));
  }
  window.lumenDriveBack = () => {
    if ($("dvSheet").classList.contains("on")) { closeSheet(); return true; }
    if (searchQ) { searchQ = ""; $("dvSearch").value = ""; load(); return true; }
    if (crumbs.length > 1) { crumbs.pop(); folderId = crumbs[crumbs.length - 1].id; load(); return true; }
    return false;
  };
  let st; $("dvSearch").oninput = () => { clearTimeout(st); st = setTimeout(() => { searchQ = $("dvSearch").value.trim(); load(); }, 300); };

  /* ---------- folders ---------- */
  $("dvNewFolder").onclick = () => {
    sheet('<h3>New folder</h3><input class="numin" id="dvFn" placeholder="Folder name" maxlength="255"><button class="btn wide mt" id="dvFnOk">Create</button>');
    $("dvFn").focus();
    $("dvFnOk").onclick = async () => {
      const name = $("dvFn").value.trim(); if (!name) return;
      const { error } = await sb.from("folders").insert({ name, parent_id: folderId });
      if (error) return toast(error.code === "23505" ? "A folder with that name already exists" : error.message, true);
      closeSheet(); load();
    };
  };
  function folderMenu(f) {
    sheet("<h3>" + esc(f.name) + '</h3><button class="dv-act" id="dvRn">✎  Rename</button><button class="dv-act bad" id="dvDel">🗑  Delete folder and everything in it</button>');
    $("dvRn").onclick = () => rename("folders", f);
    $("dvDel").onclick = async () => {
      if (!confirm("Delete “" + f.name + "” and all files inside? This can't be undone.")) return;
      const { error } = await sb.from("folders").delete().eq("id", f.id);
      if (error) return toast(error.message, true);
      closeSheet(); load(); api("purge").catch(() => {});
    };
  }
  function rename(table, obj) {
    sheet('<h3>Rename</h3><input class="numin" id="dvRnIn" maxlength="255"><button class="btn wide mt" id="dvRnOk">Save</button>');
    $("dvRnIn").value = obj.name; $("dvRnIn").focus();
    const dot = obj.name.lastIndexOf("."); try { $("dvRnIn").setSelectionRange(0, table === "files" && dot > 0 ? dot : obj.name.length); } catch (_) {}
    $("dvRnOk").onclick = async () => {
      const name = $("dvRnIn").value.trim(); if (!name || name === obj.name) return closeSheet();
      const { error } = await sb.from(table).update({ name }).eq("id", obj.id);
      if (error) return toast(error.code === "23505" ? "That name is taken" : error.message, true);
      closeSheet(); load();
    };
  }

  /* ---------- files ---------- */
  function fileMenu(f) {
    const k = kind(f.mime, f.name);
    sheet("<h3>" + esc(f.name) + '</h3><p class="dim" style="margin:0 0 10px">' + fmtSize(f.size_bytes) + " · " + esc(f.mime) + "</p>" +
      (k === "img" || k === "vid" ? '<button class="dv-act" id="dvPrev">👁  Preview</button>' : "") +
      '<button class="dv-act" id="dvDl">⬇  Download</button><button class="dv-act" id="dvSh">🔗  Share link</button>' +
      '<button class="dv-act" id="dvMv">📁  Move</button><button class="dv-act" id="dvRn">✎  Rename</button><button class="dv-act bad" id="dvDel">🗑  Delete</button>');
    if ($("dvPrev")) $("dvPrev").onclick = () => preview(f, k);
    $("dvDl").onclick = () => download(f);
    $("dvSh").onclick = () => shareSheet(f);
    $("dvMv").onclick = () => moveSheet(f);
    $("dvRn").onclick = () => rename("files", f);
    $("dvDel").onclick = async () => {
      if (!confirm("Delete “" + f.name + "”? Share links to it stop working. This can't be undone.")) return;
      const { error } = await sb.from("files").delete().eq("id", f.id);
      if (error) return toast(error.message, true);
      closeSheet(); load(); api("purge").catch(() => {});
    };
  }
  async function preview(f, k) {
    try {
      const { url } = await api("download_url", { file_id: f.id, inline: true });
      sheet("<h3>" + esc(f.name) + "</h3>" + (k === "img" ? '<img class="dv-prev" src="' + esc(url) + '">' : '<video class="dv-prev" controls playsinline src="' + esc(url) + '"></video>'));
    } catch (e) { toast(e.message, true); }
  }
  async function download(f) {
    try {
      const { url, name, mime } = await api("download_url", { file_id: f.id });
      if (native && native.download) { native.download(url, name, mime); toast("Downloading to Downloads/Lumen"); }
      else { const a = document.createElement("a"); a.href = url; a.download = name; a.click(); }
      closeSheet();
    } catch (e) { toast(e.message, true); }
  }
  async function moveSheet(f) {
    const { data } = await sb.from("folders").select("id,name,parent_id").order("name");
    const byParent = {}; (data || []).forEach((d) => (byParent[d.parent_id || "root"] = (byParent[d.parent_id || "root"] || []).concat(d)));
    const tree = (pid, depth) => (byParent[pid] || []).map((d) => '<button class="dv-act" data-to="' + d.id + '" style="padding-left:' + (14 + depth * 18) + 'px">📁  ' + esc(d.name) + "</button>" + tree(d.id, depth + 1)).join("");
    sheet('<h3>Move “' + esc(f.name) + '”</h3><button class="dv-act" data-to="">🏠  My files</button>' + tree("root", 0));
    $("dvSheetBody").querySelectorAll("[data-to]").forEach((b) => (b.onclick = async () => {
      const { error } = await sb.from("files").update({ folder_id: b.dataset.to || null }).eq("id", f.id);
      if (error) return toast(error.code === "23505" ? "Same name already there" : error.message, true);
      closeSheet(); toast("Moved"); load();
    }));
  }

  /* ---------- share links ---------- */
  async function shareSheet(f) {
    const { data: links } = await sb.from("shares").select("id,expires_at,max_downloads,download_count,revoked_at,created_at,token").eq("file_id", f.id).order("created_at", { ascending: false });
    const live = (links || []).filter((l) => !l.revoked_at);
    const status = (l) => l.expires_at && new Date(l.expires_at) < new Date() ? "expired" : l.max_downloads && l.download_count >= l.max_downloads ? "used up" : "active";
    sheet('<h3>Share “' + esc(f.name) + '”</h3><p class="dim" style="margin:0 0 8px">Anyone with the link can download this file. No account needed.</p>' +
      '<label class="fl">Link expires</label><div class="seg" id="dvExp"><button data-v="1">1 hour</button><button data-v="24">1 day</button><button data-v="168" class="on">7 days</button><button data-v="720">30 days</button><button data-v="">Never</button></div>' +
      '<label class="fl">Download limit</label><div class="seg" id="dvMax"><button data-v="" class="on">No limit</button><button data-v="1">1</button><button data-v="5">5</button><button data-v="25">25</button></div>' +
      '<button class="btn wide mt" id="dvMk">Create link</button><div id="dvNew"></div>' +
      (live.length ? '<label class="fl" style="margin-top:16px">Existing links</label>' + live.map((l) => '<div class="dv-link"><div><b>' + status(l) + "</b> · " + l.download_count + (l.max_downloads ? "/" + l.max_downloads : "") + " downloads<br><small>" + (l.expires_at ? "until " + new Date(l.expires_at).toLocaleString() : "no expiry") + '</small></div><div class="row"><button class="btn ghost" data-cp="' + l.token + '">Copy</button><button class="btn ghost" data-off="' + l.id + '">Turn off</button></div></div>').join("") : ""));
    const pick = (id) => { const s = $(id); s.querySelectorAll("button").forEach((b) => (b.onclick = () => { s.querySelectorAll("button").forEach((x) => x.classList.toggle("on", x === b)); })); return () => s.querySelector(".on").dataset.v; };
    const exp = pick("dvExp"), max = pick("dvMax");
    const linkUrl = (t) => CFG.url + "/functions/v1/share/" + t;
    $("dvMk").onclick = async () => {
      $("dvMk").disabled = true;
      try {
        const r = await api("share_create", { file_id: f.id, expires_hours: exp() ? Number(exp()) : null, max_downloads: max() ? Number(max()) : null });
        $("dvNew").innerHTML = '<div class="lcd mt" style="word-break:break-all;font-size:13px">' + esc(r.url) + '</div><div class="grid2 mt"><button class="btn ghost" id="dvCp">Copy</button><button class="btn" id="dvSn">Share…</button></div>';
        $("dvCp").onclick = () => copy(r.url);
        $("dvSn").onclick = () => native ? native.share(r.url, f.name) : (navigator.share ? navigator.share({ title: f.name, url: r.url }) : copy(r.url));
      } catch (e) { toast(e.message, true); }
      $("dvMk").disabled = false;
    };
    $("dvSheetBody").querySelectorAll("[data-cp]").forEach((b) => (b.onclick = () => copy(linkUrl(b.dataset.cp))));
    $("dvSheetBody").querySelectorAll("[data-off]").forEach((b) => (b.onclick = async () => {
      const { error } = await sb.from("shares").update({ revoked_at: new Date().toISOString() }).eq("id", b.dataset.off);
      if (error) return toast(error.message, true);
      toast("Link turned off"); shareSheet(f);
    }));
  }

  /* ---------- uploads ---------- */
  $("dvUpBtn").onclick = () => (native && native.pickFiles ? native.pickFiles() : $("dvUp").click());
  $("dvUp").onchange = async () => {
    const files = [...$("dvUp").files]; $("dvUp").value = "";
    for (const file of files) await upload(file);
    load();
  };
  function upRow(name) {
    const row = document.createElement("div"); row.className = "dv-up";
    row.innerHTML = '<div class="row between"><span class="dv-upn">' + esc(name) + '</span><span class="dim dv-upp">0%</span></div><div class="bar"><i style="width:0"></i></div>';
    $("dvUploads").appendChild(row);
    const setP = (p, txt) => { row.querySelector("i").style.width = p + "%"; row.querySelector(".dv-upp").textContent = txt || Math.round(p) + "%"; };
    return {
      setP,
      ok() { setP(100, "Done"); setTimeout(() => row.remove(), 1500); },
      fail(msg) { setP(100, "Failed"); row.classList.add("bad"); row.title = msg; toast(name + ": " + msg, true); setTimeout(() => row.remove(), 6000); },
    };
  }
  // Uploads streamed by the Android app (no CORS needed). Kotlin calls these.
  const nup = {};
  window.lumenNativeUpload = {
    async begin(id, name, size, mime) {
      const ui = upRow(name); nup[id] = { ui };
      try {
        if (size < 0) throw new Error("Can't read this file's size");
        const init = await api("upload_init", { name, size, mime, folder_id: folderId });
        nup[id].fileId = init.file_id;
        native.putFile(id, init.url, mime);
      } catch (e) { ui.fail(e.message); native.cancelUpload(id); delete nup[id]; }
    },
    progress(id, sent, total) { const u = nup[id]; if (u) u.ui.setP(total ? sent / total * 100 : 0); },
    async done(id, ok, err) {
      const u = nup[id]; if (!u) return; delete nup[id];
      if (!ok) { u.ui.fail(err || "Upload failed"); if (u.fileId) api("purge").catch(() => {}); return; }
      try { await api("upload_complete", { file_id: u.fileId }); u.ui.ok(); } catch (e) { u.ui.fail(e.message); }
      load();
    },
  };
  async function upload(file) {
    const ui = upRow(file.name), setP = ui.setP;
    try {
      const mime = file.type || "application/octet-stream";
      const init = await api("upload_init", { name: file.name, size: file.size, mime, folder_id: folderId });
      await new Promise((res, rej) => {
        const x = new XMLHttpRequest();
        x.open("PUT", init.url);
        x.setRequestHeader("Content-Type", mime);
        x.upload.onprogress = (e) => e.lengthComputable && setP(e.loaded / e.total * 100);
        x.onload = () => (x.status >= 200 && x.status < 300 ? res() : rej(new Error("Storage refused the upload (" + x.status + ")")));
        x.onerror = () => rej(new Error("Upload blocked by the network"));
        x.send(file);
      });
      await api("upload_complete", { file_id: init.file_id });
      ui.ok();
    } catch (e) {
      ui.fail(e.message);
    }
  }
  window.lumenDriveRefresh = () => user && load();
})();
