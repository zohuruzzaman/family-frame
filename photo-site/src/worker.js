// Family photo site: one private link (inside a QR code) to upload and manage the TV's photos.
// Storage in R2 (free up to 10 GB):  p/<id>.jpg on the TV   s/<id>.jpg "Ready to send" (uploaded, waiting for Sync now)
//   th/<id>.jpg thumbnail   t/<id>.jpg in Trash   meta/changed (TV resync marker)   meta/tvseen (TV's last check)
// Photo details (date taken, added, by, deleted) live in each object's custom metadata, so one list() returns them all.
// Code below uses short names like "p:<id>"; the store() helpers map them to R2 object keys.
// Keys (secrets): UPLOAD_KEY = the QR link's key (upload/manage), TV_KEY = the TV's read-only key.
import PAGE from "./page.html";
import ICON192 from "./icon-192.png";
import ICON512 from "./icon-512.png";

const ID = /^[0-9a-f]{32}$/;
const CAP_BYTES = 10 * 1024 ** 3;  // default storage cap: above it, largest photos go first
// Per-site cap from family.json "capGB" (CAP_GB var). All sites share the account's 10 GB free R2 space, so the caps of
// all families together should stay at or under 10 GB (each family's capGB is in its family.json).
const capOf = (env) => Number(env.CAP_BYTES) || (Number(env.CAP_GB) > 0 ? Number(env.CAP_GB) * 1024 ** 3 : CAP_BYTES); // CAP_BYTES: test override only
const FREE_BYTES = 10 * 1024 ** 3; // R2 free allowance
const GID = /^AF1Qip[\w-]{10,300}$/; // Google Photos item id

// "Something changed" marker for the TV: it polls /tv/changed cheaply and only syncs when this moves.
const touch = (env) => env.PHOTOS.put("meta/changed", String(Date.now()));
async function changedAt(env) { const o = await env.PHOTOS.get("meta/changed"); return o ? Number(await o.text()) : 0; }
// Google album photos hidden from the TV (they can't be deleted from Google here; only the album owner can).
async function getCrops(env) { const o = await env.PHOTOS.get("meta/crops.json"); return o ? await o.json() : {}; } // key -> [x, y, w, h] (0..1)
async function getVedits(env) { const o = await env.PHOTOS.get("meta/vedits.json"); return o ? await o.json() : {}; } // key -> { mute, trim: [s, e] }
async function getHidden(env) { const o = await env.PHOTOS.get("meta/hidden.json"); return o ? await o.json() : []; }
const setHidden = (env, list) => env.PHOTOS.put("meta/hidden.json", JSON.stringify(list));

// ---- Storage guardrail (owner's rules) ----
// - Never above CAP_BYTES: every upload is checked BEFORE it is stored; if it can't fit even after freeing, it is refused.
// - Above 90 % (counting the upload): this update lowers usage by at least 1 % of the cap (frees the upload's size + 1 %),
//   and every following update does the
//   same until usage is under 80 % ("cleaning" mode, kept in meta/guard.json). 80 % or less = safe.
// - Freeing deletes for good, largest file first, then the next largest: photos/videos on the TV and in Trash.
//   "Ready to send" is never touched (not yet decided by the family). Each run is logged in meta/guard.json.
const GUARD_HIGH = 0.9, GUARD_LOW = 0.8, GUARD_STEP = 0.01;

// Pure plan (no storage access, so it can be tested on its own). objs: [{ name, bytes }] = what may be deleted
// (bytes incl. its thumbnail). Returns which to delete and the result.
function planFree(objs, total, incoming, cap, cleaning) {
  const after = total + incoming;
  const on = after > GUARD_HIGH * cap || (cleaning && after > GUARD_LOW * cap);
  // While cleaning, usage must actually go DOWN by 1 % of the cap per update: free the incoming bytes plus 1 %.
  const need = Math.max(on ? incoming + GUARD_STEP * cap : 0, after - cap);
  const del = [];
  let freed = 0;
  if (need > 0) {
    for (const o of [...objs].sort((a, b) => b.bytes - a.bytes)) { // largest first
      if (freed >= need) break;
      del.push(o.name); freed += o.bytes;
    }
  }
  const left = after - freed;
  return { del, freed, before: after, after: left, fits: left <= cap, cleaning: (on || cleaning) && left > GUARD_LOW * cap };
}

async function usage(env) {
  const thumbs = new Map(), objs = [];
  let total = 0, staged = 0;
  for (const p of ["p:", "s:", "t:", "th:"]) for (const o of await listAll(env, p)) {
    total += o.size || 0;
    if (p === "th:") thumbs.set(idOf(o.name), o.size || 0);
    else if (p === "s:") staged += o.size || 0;
    else objs.push(o);
  }
  return { total, staged, objs: objs.map((o) => ({ name: o.name, bytes: (o.size || 0) + (thumbs.get(idOf(o.name)) || 0) })) };
}
async function getGuard(env) { const o = await env.PHOTOS.get("meta/guard.json"); return o ? await o.json() : { cleaning: false, log: [] }; }

// Run on every update (upload, Sync now, rotate/trim) and hourly. incoming = bytes about to be stored.
// Returns true if the incoming bytes fit under the cap (after freeing).
async function guard(env, incoming, why) {
  const cap = capOf(env);
  const u = await usage(env), g = await getGuard(env);
  const plan = planFree(u.objs, u.total, incoming, cap, !!g.cleaning);
  let onTv = false;
  for (const name of plan.del) {
    const id = idOf(name);
    if (name.startsWith("p:")) onTv = true;
    await store.del(env, [name, "th:" + id]);
  }
  if (plan.del.length || plan.cleaning !== !!g.cleaning) {
    g.cleaning = plan.cleaning;
    if (plan.del.length) {
      g.log = [{ at: Date.now(), why, n: plan.del.length, bytes: plan.freed, before: plan.before, after: plan.after }, ...(g.log || [])].slice(0, 30);
      console.log("storage guard (" + why + "): deleted " + plan.del.length + " largest file(s), " + Math.round(plan.freed / 1048576) + " MB");
    }
    await env.PHOTOS.put("meta/guard.json", JSON.stringify(g));
  }
  if (onTv) await touch(env);
  return plan.fits;
}
const FULL = "Storage is full. Remove some photos or videos (and empty Trash), then try again.";
const TRASH_DAYS = 30;
const MAX_PHOTO = 8 * 1024 * 1024, MAX_THUMB = 1024 * 1024;
// Videos (up to 2 min, played with sound on the TV). The phone accepts up to 150 MB and shrinks them to 720p with
// sound at a bitrate aiming for <= ~18 MB (2.5 Mbit/s for short clips, ~1.1 Mbit/s for 2 min).
// Stored like photos (same p/ t/ th/ keys; the ".jpg" in the object name is historical) with kind=video metadata.
const MAX_VIDEO = 95 * 1024 * 1024; // Cloudflare free plan: requests up to 100 MB
const MAX_SECONDS = 125;            // "2 minutes" with a little slack
const VIDEO_TYPES = ["video/mp4", "video/webm", "video/quicktime"];

export default {
  async fetch(req, env, ctx) {
    const url = new URL(req.url);
    const path = url.pathname;
    try {
      if (req.method === "GET" && (path === "/" || path === "/index.html")) return page(env);
      if (path === "/robots.txt") return text("User-agent: *\nDisallow: /\n");
      if (path === "/manifest.webmanifest") return manifest(env);
      if (path === "/sw.js") return new Response(SW, { headers: { "Content-Type": "text/javascript", "Cache-Control": "no-cache" } });
      if (path === "/icon-192.png") return png(ICON192);
      if (path === "/icon-512.png") return png(ICON512);

      // ---- TV (read-only key in the query string) ----
      if (path.startsWith("/tv/")) {
        if (!same(url.searchParams.get("k"), env.TV_KEY)) return err(401, "bad key");
        // TV app self-update: versions published by publish-tv-apps.ps1 (R2 meta/update.json + apk/<file>).
        if (path === "/tv/update") {
          const o = await env.PHOTOS.get("meta/update.json");
          const apps = o ? (await o.json()).apps || [] : [];
          const k = encodeURIComponent(url.searchParams.get("k"));
          return json({ apps: apps.map((a) => ({ pkg: a.pkg, version: a.version, sha256: a.sha256, url: url.origin + "/tv/apk/" + a.file + "?k=" + k })) });
        }
        if (path.startsWith("/tv/apk/")) {
          const name = path.slice(8);
          const o = /^[\w.-]+\.apk$/.test(name) ? await env.PHOTOS.get("apk/" + name) : null;
          return o ? new Response(o.body, { headers: { "Content-Type": "application/vnd.android.package-archive", "Cache-Control": "no-store" } }) : err(404, "not found");
        }
        if (path === "/tv/changed") return json({ changed: await changedAt(env) });
        if (path === "/tv/synced") { // the TV reports a finished sync (shown on the page's Sync now progress bar)
          const n = (k) => Math.max(0, Math.min(1e6, parseInt(url.searchParams.get(k) || "0", 10) || 0));
          await env.PHOTOS.put("meta/tvsynced", JSON.stringify({ at: Date.now(), added: n("added"), removed: n("removed"), failed: n("failed"), files: n("files") }));
          return json({ ok: true });
        }
        if (path === "/tv/list") {
          ctx.waitUntil(env.PHOTOS.put("meta/tvseen", String(Date.now()))); // shown on the page: "TV last updated …"
          const photos = (await listAll(env, "p:")).map((k) => { const md = k.metadata || {};
            return md.kind === "video" ? { id: idOf(k.name), taken: md.taken || "", video: true, type: md.type || "video/mp4",
              lat: md.lat || "", lon: md.lon || "", dur: Number(md.dur || 0) } : { id: idOf(k.name), taken: md.taken || "" }; });
          return json({ photos, hiddenGoogle: await getHidden(env), crops: await getCrops(env), vedits: await getVedits(env), changed: await changedAt(env) });
        }
        const id = path.slice(8).replace(/\.jpg$/, "");
        return ID.test(id) ? image(env, "p:" + id, false, req) : err(404, "not found");
      }

      // ---- Thumbnails / full view on the page (signed per photo, so <img> tags need no key) ----
      const m = path.match(/^\/(th|img|timg|simg)\/([0-9a-f]{32})$/);
      if (m && req.method === "GET") {
        if (!same(url.searchParams.get("s"), await sign(env, m[2]))) return err(403, "bad signature");
        return image(env, ({ th: "th:", img: "p:", timg: "t:", simg: "s:" })[m[1]] + m[2], true, req);
      }

      // ---- Page API (upload key in the X-Key header) ----
      if (path.startsWith("/api/")) {
        if (!same(req.headers.get("X-Key"), env.UPLOAD_KEY)) return err(401, "This link is not valid any more.");
        if (path === "/api/list" && req.method === "GET") return json(await list(env));
        if (path === "/api/google" && req.method === "GET") {
          const g = await google(env, ctx, url.searchParams.get("fresh") === "1"), hidden = new Set(await getHidden(env));
          return json({ ...g, photos: g.photos.map((p) => ({ ...p, hidden: hidden.has(p.gid) })) });
        }
        if (req.method !== "POST") return err(405, "method");
        if (path === "/api/upload") return await upload(req, env);
        if (path === "/api/vthumb") return await videoThumb(req, env);
        if (path === "/api/syncnow") return json(await syncNow(env));
        if (path === "/api/report") { // preview (or send now) the monthly email: { month: "YYYY-MM" (default: this month), send: true }
          const b = await req.json().catch(() => ({})), month = /^\d{4}-\d{2}$/.test(b.month || "") ? b.month : monthKey(Date.now());
          const r = await buildReport(env, ctx, month);
          return json({ ...r, result: b.send ? await sendReport(env, r) : null });
        }
        if (path === "/api/setdate") { // correct the date taken (videos); R2 metadata can only change by rewriting
          const body = await req.json().catch(() => ({})), id = String(body.id || ""), taken = String(body.taken || "");
          if (!/^[0-9a-f]{16,64}$/.test(id) || !/^\d{4}-\d{2}-\d{2}$/.test(taken)) return err(400, "bad request");
          for (const pre of ["p:", "s:"]) {
            const o = await env.PHOTOS.get(store.key(pre + id));
            if (!o) continue;
            const md = { ...(o.customMetadata || {}), taken };
            const buf = await o.arrayBuffer(); // read fully first (max ~95 MB), then rewrite the same key
            await store.put(env, pre + id, buf, md, o.httpMetadata?.contentType);
            if (pre === "p:") await touch(env); // the TV re-reads dates on its next sync
            return json({ ok: true });
          }
          return err(404, "not found");
        }
        if (path === "/api/emptytrash") { // delete everything in Trash for good (+ thumbnails)
          let n = 0;
          for (const o of await listAll(env, "t:")) { const id = idOf(o.name); await store.del(env, ["t:" + id, "th:" + id]); n++; }
          return json({ deleted: n });
        }
        if (path === "/api/video") return await uploadVideo(req, env, url);
        const body = await req.json().catch(() => ({}));
        if (path === "/api/hide" || path === "/api/unhide") {
          if (!GID.test(body.gid || "")) return err(400, "bad id");
          const list = (await getHidden(env)).filter((g) => g !== body.gid);
          if (path === "/api/hide") list.push(body.gid);
          await setHidden(env, list); await touch(env);
          return json({ ok: true });
        }
        if (path === "/api/vedit") { // video edits for the TV: sound on/off, trim [start s, end s]; reset = undo all
          const key = String(body.key || "");
          if (!/^([0-9a-f]{32}|g:[\w-]{6,200})$/.test(key)) return err(400, "bad key");
          const all = await getVedits(env), e = { ...(all[key] || {}) };
          if (body.reset) { delete e.mute; delete e.trim; }
          if ("mute" in body) { if (body.mute === true) e.mute = true; else delete e.mute; }
          if ("trim" in body) {
            const t = body.trim;
            if (t === null) delete e.trim;
            else if (Array.isArray(t) && t.length === 2 && t.every((v) => typeof v === "number" && v >= 0 && v <= 300) && t[1] - t[0] >= 0.9)
              e.trim = t.map((v) => Math.round(v * 10) / 10);
            else return err(400, "bad trim");
          }
          if (Object.keys(e).length) all[key] = e; else delete all[key];
          await env.PHOTOS.put("meta/vedits.json", JSON.stringify(all)); await touch(env);
          return json({ ok: true, edit: all[key] || null });
        }
        if (path === "/api/crop") { // "Crop to fit TV": key = site photo id or "g:<google id>"; rect null = undo
          const key = String(body.key || ""), r = body.rect;
          if (!/^([0-9a-f]{32}|g:[\w-]{6,200})$/.test(key)) return err(400, "bad key");
          const crops = await getCrops(env);
          if (r === null) delete crops[key];
          else {
            const okNum = Array.isArray(r) && r.length === 4 && r.every((v) => typeof v === "number" && v >= 0 && v <= 1);
            if (!okNum || r[2] < 0.05 || r[3] < 0.05 || r[0] + r[2] > 1.001 || r[1] + r[3] > 1.001) return err(400, "bad crop");
            crops[key] = r.map((v) => Math.round(v * 10000) / 10000);
          }
          await env.PHOTOS.put("meta/crops.json", JSON.stringify(crops)); await touch(env);
          return json({ ok: true });
        }
        if (!ID.test(body.id || "")) return err(400, "bad id");
        if (path === "/api/delete") { const r = await move(env, "p:", "t:", body.id, true); await touch(env); if (r.ok) await bump(env, "removed"); return json(r); }
        if (path === "/api/restore") { const r = await move(env, "t:", "p:", body.id, false); await touch(env); if (r.ok) await bump(env, "restored"); return json(r); }
        if (path === "/api/unstage") { // "Don't send": removed from the tray for good (it was never on the TV)
          await store.del(env, ["s:" + body.id, "th:" + body.id]);
          return json({ ok: true });
        }
        if (path === "/api/forget") {
          await store.del(env, ["t:" + body.id, "th:" + body.id]);
          return json({ ok: true });
        }
      }
      return err(404, "not found");
    } catch (e) {
      return err(500, String(e && e.message || e));
    }
  },

  // Every 5 min: has the Google album changed? (then the TV resyncs). Hourly (at :15): empty old Trash, keep under the cap.
  async scheduled(event, env, ctx) {
    if (event.cron === REPORT_CRON) { // 1st of the month: last month's report by email
      const prev = new Date(event.scheduledTime); prev.setUTCDate(0); // last day of the previous month
      const r = await buildReport(env, ctx, monthKey(prev.getTime()));
      const res = await sendReport(env, r);
      await env.PHOTOS.put("meta/lastreport.json", JSON.stringify({ at: Date.now(), subject: r.subject, ...res }));
      console.log("monthly report: " + JSON.stringify(res));
      return;
    }
    try { await checkGoogle(env, ctx); } catch (e) { console.log("google check failed: " + e); }
    if (new Date(event.scheduledTime).getUTCMinutes() !== 15 && !env.CAP_BYTES) return;
    const cutoff = Date.now() - TRASH_DAYS * 86400000;
    for (const k of await listAll(env, "t:")) {
      if (Number(k.metadata?.deleted || 0) < cutoff) {
        const id = idOf(k.name);
        await store.del(env, ["t:" + id, "th:" + id]);
      }
    }
    await guard(env, 0, "hourly");
  },
};

async function upload(req, env) {
  const f = await req.formData();
  const id = String(f.get("id") || "");
  const photo = f.get("photo"), thumb = f.get("thumb");
  if (!ID.test(id) || !photo || !thumb || typeof photo === "string" || typeof thumb === "string") return err(400, "bad upload");
  if (photo.size > MAX_PHOTO || thumb.size > MAX_THUMB) return err(413, "too big");
  const pb = await photo.arrayBuffer(), tb = await thumb.arrayBuffer();
  if (!isJpeg(pb) || !isJpeg(tb)) return err(415, "not a JPEG");
  if (await exists(env, "p:" + id) || await exists(env, "s:" + id)) return json({ status: "duplicate" });
  if (await exists(env, "t:" + id)) { await move(env, "t:", "s:", id, false); return json({ status: "restored" }); }
  const taken = /^\d{4}-\d{2}-\d{2}$/.test(String(f.get("taken") || "")) ? String(f.get("taken")) : "";
  const meta = { taken, added: Date.now(), by: String(f.get("by") || "").slice(0, 40) };
  // Rotate from the page: "replace" = the photo this one was turned from. It keeps that one's date, name and "added"
  // time and takes its place (on the TV: straight onto the TV; in Ready to send: stays there). The old one is
  // deleted (no Trash: it is the same photo), and so is its crop (it was for the old orientation).
  const old = String(f.get("replace") || ""), oldWhere = ID.test(old) && old !== id
    ? (await exists(env, "p:" + old) ? "p:" : await exists(env, "s:" + old) ? "s:" : "") : "";
  if (oldWhere) {
    const om = (await env.PHOTOS.head(store.key(oldWhere + old))).customMetadata || {};
    for (const k of ["taken", "by", "added"]) if (om[k]) meta[k] = om[k];
  }
  if (!(await guard(env, pb.byteLength + tb.byteLength, "upload"))) return err(507, FULL); // never above the cap
  await store.put(env, "th:" + id, tb);
  await store.put(env, "s:" + id, pb, meta); // waits in "Ready to send" until Sync now
  if (oldWhere) {
    if (oldWhere === "p:") await move(env, "s:", "p:", id, false);
    await store.del(env, [oldWhere + old, "th:" + old]);
    const crops = await getCrops(env);
    if (crops[old]) { delete crops[old]; await env.PHOTOS.put("meta/crops.json", JSON.stringify(crops)); }
    if (oldWhere === "p:") await touch(env);
    return json({ status: "replaced" });
  }
  await bump(env, "photos", pb.byteLength, meta.by);
  return json({ status: "added" });
}

// Video step 1 (before the phone spends time shrinking it): duplicate/Trash check, and the thumbnail.
async function videoThumb(req, env) {
  const f = await req.formData();
  const id = String(f.get("id") || ""), thumb = f.get("thumb");
  if (!ID.test(id) || !thumb || typeof thumb === "string" || thumb.size > MAX_THUMB) return err(400, "bad upload");
  if (await exists(env, "p:" + id) || await exists(env, "s:" + id)) return json({ status: "duplicate" });
  if (await exists(env, "t:" + id)) { await move(env, "t:", "s:", id, false); return json({ status: "restored" }); }
  const tb = await thumb.arrayBuffer();
  if (!isJpeg(tb)) return err(415, "not a JPEG");
  await store.put(env, "th:" + id, tb);
  return json({ status: "ok" });
}

// Video step 2: the (shrunk) video itself, streamed straight into storage. Details come in the query string.
async function uploadVideo(req, env, url) {
  const q = url.searchParams, id = q.get("id") || "", type = (q.get("type") || "").split(";")[0];
  const len = Number(req.headers.get("Content-Length") || 0), dur = Number(q.get("dur") || 0);
  if (!ID.test(id) || !VIDEO_TYPES.includes(type) || !req.body) return err(400, "bad upload");
  if (!len || len > MAX_VIDEO) return err(413, "too big");
  if (!(dur > 0 && dur <= MAX_SECONDS)) return err(400, "Videos can be up to 2 minutes long.");
  if (!(await exists(env, "th:" + id))) return err(400, "send the thumbnail first");
  if (await exists(env, "p:" + id) || await exists(env, "s:" + id)) return json({ status: "duplicate" });
  const num = (v) => /^[+-]?\d{1,3}(\.\d+)?$/.test(v || "") ? v : "";
  const taken = /^\d{4}-\d{2}-\d{2}$/.test(q.get("taken") || "") ? q.get("taken") : "";
  const meta = { kind: "video", type, dur: Math.round(dur), taken, lat: num(q.get("lat")), lon: num(q.get("lon")),
    added: Date.now(), by: (q.get("by") || "").slice(0, 40) };
  // Trim from the page: "replace" = the video this one was cut from. It keeps that one's date, place, name and
  // "added" time, and takes its place (on the TV: the old one goes to Trash; in Ready to send: the old one is dropped).
  const old = q.get("replace") || "", oldWhere = ID.test(old) && old !== id
    ? (await exists(env, "p:" + old) ? "p:" : await exists(env, "s:" + old) ? "s:" : "") : "";
  if (oldWhere) {
    const om = (await env.PHOTOS.head(store.key(oldWhere + old))).customMetadata || {};
    for (const k of ["taken", "lat", "lon", "by", "added"]) if (om[k]) meta[k] = om[k];
  }
  if (!(await guard(env, len, "video"))) return err(507, FULL); // never above the cap
  await store.put(env, "s:" + id, req.body, meta, type);
  // Make sure it really is a video (MP4/MOV: "ftyp" at byte 4; WebM: 1A 45 DF A3).
  const head = await env.PHOTOS.get(store.key("s:" + id), { range: { offset: 0, length: 12 } });
  const b = new Uint8Array(head ? await head.arrayBuffer() : new ArrayBuffer(0));
  const ok = (b[4] === 0x66 && b[5] === 0x74 && b[6] === 0x79 && b[7] === 0x70) || (b[0] === 0x1a && b[1] === 0x45 && b[2] === 0xdf && b[3] === 0xa3);
  if (!ok) { await store.del(env, ["s:" + id, "th:" + id]); return err(415, "not a video"); }
  if (oldWhere === "p:") {
    await move(env, "s:", "p:", id, false); // straight onto the TV in place of the old one
    await move(env, "p:", "t:", old, true);
    const ve = await getVedits(env); // keep its sound setting
    if (ve[old]) { ve[id] = ve[old]; delete ve[old]; await env.PHOTOS.put("meta/vedits.json", JSON.stringify(ve)); }
    await touch(env);
  } else if (oldWhere === "s:") await store.del(env, ["s:" + old, "th:" + old]);
  if (!oldWhere) await bump(env, "videos", len, meta.by);
  return json({ status: oldWhere ? "replaced" : "added" });
}

// Sync now: everything in "Ready to send" goes on the TV, and the TV is told to bring its storage in line with the
// site (download new, delete removed) at its next check (within ~2 min while it is on).
async function syncNow(env) {
  let sent = 0;
  for (const o of await listAll(env, "s:")) { const r = await move(env, "s:", "p:", idOf(o.name), false); if (r.ok) sent++; }
  await guard(env, 0, "sync");
  await touch(env);
  if (sent) await bump(env, "sent", 0, undefined, sent);
  return { sent };
}

const exists = async (env, key) => !!(await env.PHOTOS.head(store.key(key)));

// ---- Monthly email report (owner's request 2026-12-23) ----
// Each month's activity is counted in meta/stats/<YYYY-MM>.json. On the 1st (03:00 UTC = 09:00 in Bangladesh) last
// month's report is emailed via Resend (free plan; without an own domain it can only send to the Resend account's own
// address). Secrets: RESEND_KEY (Resend API key) and REPORT_TO (that address). Without them nothing is sent.
const REPORT_CRON = "0 3 1 * *";
const monthKey = (t) => new Date(t).toISOString().slice(0, 7);
async function bump(env, what, bytes, by, n = 1) {
  try {
    const k = "meta/stats/" + monthKey(Date.now()) + ".json", o = await env.PHOTOS.get(k), s = o ? await o.json() : {};
    s[what] = (s[what] || 0) + n;
    if (bytes) s[what + "Bytes"] = (s[what + "Bytes"] || 0) + bytes;
    if (by !== undefined) { s.by = s.by || {}; const who = String(by || "").trim() || "(no name)"; s.by[who] = (s.by[who] || 0) + 1; }
    await env.PHOTOS.put(k, JSON.stringify(s));
  } catch (e) { console.log("stats: " + e); }
}
const size = (b) => b >= 1024 ** 3 ? (b / 1024 ** 3).toFixed(2) + " GB" : b >= 1048576 ? Math.round(b / 1048576) + " MB" : Math.ceil(b / 1024) + " KB";
const nn = (n, one) => n + " " + one + (n === 1 ? "" : "s");
const escR = (s) => String(s).replace(/[&<>"]/g, (ch) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" })[ch]);

async function buildReport(env, ctx, month) {
  const cap = capOf(env);
  const L = {}; let total = 0;
  for (const p of ["p:", "s:", "t:", "th:"]) { L[p] = await listAll(env, p); for (const o of L[p]) total += o.size || 0; }
  const sum = (a) => a.reduce((x, o) => x + (o.size || 0), 0), isVid = (o) => (o.metadata || {}).kind === "video";
  const pct = Math.round(total / cap * 100), state = pct <= 80 ? "safe" : pct <= 90 ? "getting full" : "nearly full (automatic clean-up is on)";
  const so = await env.PHOTOS.get("meta/stats/" + month + ".json"); let st = so ? await so.json() : null;
  if (!st) { // no counts kept for that month (before this feature): use what is still stored
    st = { by: {} };
    for (const o of [...L["p:"], ...L["s:"], ...L["t:"]]) {
      const md = o.metadata || {};
      if (monthKey(Number(md.added || 0)) !== month) continue;
      const k = isVid(o) ? "videos" : "photos"; st[k] = (st[k] || 0) + 1; st[k + "Bytes"] = (st[k + "Bytes"] || 0) + (o.size || 0);
      const who = String(md.by || "").trim() || "(no name)"; st.by[who] = (st.by[who] || 0) + 1;
    }
    st.estimated = true;
  }
  const g = await getGuard(env), freed = (g.log || []).filter((e) => monthKey(e.at) === month);
  const seenO = await env.PHOTOS.get("meta/tvseen"), seen = seenO ? Number(await seenO.text()) : 0;
  let gcount = null; try { if (env.GOOGLE_ALBUM) gcount = (await google(env, ctx, false)).photos.length; } catch (e) { }
  const monthName = new Date(month + "-01T00:00:00Z").toLocaleString("en-GB", { month: "long", year: "numeric", timeZone: "UTC" });
  const day = (t) => new Date(t).toLocaleString("en-GB", { day: "numeric", month: "long", hour: "2-digit", minute: "2-digit", timeZone: "Asia/Dhaka" });
  const onTvV = L["p:"].filter(isVid).length, onTvP = L["p:"].length - onTvV;
  const by = Object.entries(st.by || {}).sort((a, b) => b[1] - a[1]);
  const rows = [
    ["Storage", `${size(total)} of ${size(cap)} used (${pct} %): ${state}`],
    ["On the TV", `${nn(onTvP, "photo")}, ${nn(onTvV, "video")} (${size(sum(L["p:"]))})` + (gcount !== null ? ` + ${gcount} from the Google album` : "")],
    ["Ready to send", L["s:"].length ? `${L["s:"].length} waiting for Sync now (${size(sum(L["s:"]))})` : "nothing waiting"],
    ["Trash", L["t:"].length ? `${L["t:"].length} (${size(sum(L["t:"]))}), emptied automatically after ${TRASH_DAYS} days` : "empty"],
    [`Uploaded in ${monthName}`, `${nn(st.photos || 0, "photo")} (${size(st.photosBytes || 0)}), ${nn(st.videos || 0, "video")} (${size(st.videosBytes || 0)})` + (st.estimated ? " (from what is still stored)" : "")],
    ["Uploaded by", by.length ? by.map(([w, n]) => `${w}: ${n}`).join(", ") : "nobody"],
    ...(st.estimated ? [] : [["Sent to the TV / removed", `${st.sent || 0} sent with Sync now, ${st.removed || 0} removed, ${st.restored || 0} restored`]]),
    ["Automatic clean-up", freed.length ? `${nn(freed.reduce((x, e) => x + e.n, 0), "largest file")} deleted (${size(freed.reduce((x, e) => x + e.bytes, 0))}) to stay under the cap` : "none needed"],
    ["TV last checked in", seen ? day(seen) + (Date.now() - seen > 2 * 86400000 ? " (more than 2 days ago: is the TV on and online?)" : "") : "never"],
  ];
  const title = (env.SHORT_NAME || "Family Frame") + ": monthly report, " + monthName;
  const text = title + "\n\n" + rows.map(([a, b]) => a + ": " + b).join("\n") + "\n";
  const color = pct <= 80 ? "#2f7d4f" : pct <= 90 ? "#b26a00" : "#c0392b";
  const html = `<div style="font-family:Arial,sans-serif;font-size:15px;color:#222;max-width:560px">
<h2 style="font-size:19px;margin:0 0 12px">${escR(title)}</h2>
<div style="background:#eee;border-radius:6px;height:14px;margin:0 0 6px"><div style="background:${color};width:${Math.min(100, pct)}%;height:14px;border-radius:6px"></div></div>
<table style="border-collapse:collapse;width:100%">${rows.map(([a, b]) => `<tr><td style="padding:6px 10px 6px 0;color:#666;vertical-align:top;white-space:nowrap">${escR(a)}</td><td style="padding:6px 0">${escR(b)}</td></tr>`).join("")}</table>
<p style="color:#888;font-size:12px;margin-top:16px">Sent automatically on the 1st of every month by the family photo site.</p></div>`;
  return { month, subject: title, text, html };
}

async function sendReport(env, r) {
  if (!env.RESEND_KEY || !env.REPORT_TO) return { sent: false, why: "RESEND_KEY / REPORT_TO not set" };
  const name = String(env.SHORT_NAME || "Family Frame").replace(/[<>",]/g, "");
  const res = await fetch("https://api.resend.com/emails", {
    method: "POST", headers: { Authorization: "Bearer " + env.RESEND_KEY, "Content-Type": "application/json" },
    body: JSON.stringify({ from: name + " <onboarding@resend.dev>", to: [env.REPORT_TO], subject: r.subject, text: r.text, html: r.html }),
  });
  return { sent: res.ok, status: res.status, ...(res.ok ? {} : { detail: (await res.text()).slice(0, 300) }) };
}

async function list(env) {
  const out = async (prefix, kind) => Promise.all((await listAll(env, prefix)).map(async (k) => {
    const id = idOf(k.name), md = k.metadata || {};
    return { id, kind, taken: md.taken || "", added: Number(md.added || 0), deleted: Number(md.deleted || 0),
      by: md.by || "", sig: await sign(env, id), ...(md.kind === "video" ? { video: true, dur: Number(md.dur || 0) } : {}) };
  }));
  const photos = (await out("p:", "photo")).sort((a, b) => b.added - a.added);
  const trash = (await out("t:", "trash")).sort((a, b) => b.deleted - a.deleted);
  const staged = (await out("s:", "staged")).sort((a, b) => b.added - a.added);
  let bytes = 0;
  for (const p of ["p:", "s:", "th:", "t:"]) for (const o of await listAll(env, p)) bytes += o.size || 0;
  const seen = await env.PHOTOS.get("meta/tvseen"), synced = await env.PHOTOS.get("meta/tvsynced");
  return { photos, trash, staged, tvSeen: seen ? Number(await seen.text()) : 0, tvSynced: synced ? await synced.json() : null, crops: await getCrops(env), vedits: await getVedits(env), trashDays: TRASH_DAYS, bytes, freeBytes: FREE_BYTES, capBytes: capOf(env), guard: await getGuard(env) };
}

// Delete = move to Trash (stamped with the time, for the 30-day clean-up); restore = move back.
async function move(env, from, to, id, deleting) {
  const o = await env.PHOTOS.get(store.key(from + id));
  if (!o) return { ok: false };
  const md = { ...(o.customMetadata || {}) };
  if (deleting) md.deleted = String(Date.now()); else delete md.deleted;
  await store.put(env, to + id, o.body.pipeThrough(new FixedLengthStream(o.size)), md, o.httpMetadata?.contentType); // streamed (videos are big)
  await store.del(env, [from + id]);
  return { ok: true };
}

// R2 storage helpers. "p:<id>" <-> "p/<id>.jpg". Metadata values must be strings in R2.
const store = {
  key: (k) => k.replace(":", "/") + ".jpg",
  put: (env, k, buf, meta, type) => env.PHOTOS.put(store.key(k), buf, { httpMetadata: { contentType: type || "image/jpeg" },
    customMetadata: meta ? Object.fromEntries(Object.entries(meta).map(([a, b]) => [a, String(b)])) : undefined }),
  del: (env, ks) => env.PHOTOS.delete(ks.map(store.key)),
};

// Lists objects under "p:", "th:" or "t:" as { name: "p:<id>", metadata, size }.
async function listAll(env, prefix) {
  const all = [];
  let cursor;
  do {
    const r = await env.PHOTOS.list({ prefix: prefix.replace(":", "/"), cursor, include: ["customMetadata"], limit: 1000 });
    for (const o of r.objects) all.push({ name: o.key.replace("/", ":").replace(/\.jpg$/, ""), metadata: o.customMetadata, size: o.size });
    cursor = r.truncated ? r.cursor : undefined;
  } while (cursor);
  return all;
}

// Google Photos shared album, read-only, for display on the page (cached 30 min).
// Google can't notify us, so the 5-minute cron compares the album's item list with the last one seen;
// any change (added/removed photo) moves the "changed" marker and the TV syncs within minutes.
async function checkGoogle(env, ctx) {
  if (!env.GOOGLE_ALBUM) return;
  const g = await google(env, ctx, true);
  if (!g.photos.length) return; // unreadable right now: don't treat as "everything removed"
  const ids = g.photos.map((p) => p.gid).sort().join(",");
  const fp = [...new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(ids)))].slice(0, 16)
    .map((b) => b.toString(16).padStart(2, "0")).join("");
  const o = await env.PHOTOS.get("meta/google.txt");
  const old = o ? await o.text() : "";
  if (old === fp) return;
  await env.PHOTOS.put("meta/google.txt", fp);
  await touch(env);
  console.log("google album changed (" + g.photos.length + " photos): TV will resync");
}

async function google(env, ctx, fresh) {
  if (!env.GOOGLE_ALBUM) return { photos: [] };
  const cacheKey = new Request("https://cache.local/google5?" + encodeURIComponent(env.GOOGLE_ALBUM));
  const hit = fresh ? null : await caches.default.match(cacheKey);
  if (hit) return hit.json();
  const UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";
  const r = await fetch(env.GOOGLE_ALBUM, { headers: { "User-Agent": UA }, redirect: "follow" });
  const html = await r.text();
  const photos = [];
  const add = (items) => {
    for (const it of items || []) {
      if (!Array.isArray(it) || typeof it[0] !== "string" || !Array.isArray(it[1])) continue;
      const u = it[1][0];
      if (typeof u !== "string" || !u.startsWith("https://lh3.googleusercontent.com/")) continue;
      // Date taken (it[2] UTC ms + it[4] zone offset ms) and, for videos, the duration (extra object "76647426").
      const extra = it[it.length - 1], vid = extra && typeof extra === "object" && !Array.isArray(extra) ? extra["76647426"] : null;
      const taken = typeof it[2] === "number" && it[2] > 0 ? new Date(it[2] + (typeof it[4] === "number" ? it[4] : 0)).toISOString().slice(0, 10) : "";
      const dur = Array.isArray(vid) && vid[0] > 0 ? Math.round(vid[0] / 1000) : 0;
      photos.push({ gid: it[0], thumb: u + "=w400-h400-c", full: u + "=w1600-h1600", taken, ...(dur ? { video: true, dur, vurl: u + "=m22" } : {}) });
    }
  };
  // The album's share id + key (from the redirect) give each photo its own link in Google Photos (clean-up list).
  const shareId = (r.url.match(/\/share\/([\w-]+)/) || [])[1], shareKey = (r.url.match(/[?&]key=([\w-]+)/) || [])[1];
  const ds = html.match(/AF_initDataCallback\(\{key: 'ds:1'[\s\S]*?data:(\[[\s\S]*?\]), sideChannel/);
  if (ds) {
    const data = JSON.parse(ds[1]);
    add(data[1]);
    let token = data[2];
    const id = (r.url.match(/\/share\/([\w-]+)/) || [])[1], key = (r.url.match(/[?&]key=([\w-]+)/) || [])[1];
    for (let page = 0; token && id && key && page < 100; page++) {
      const freq = JSON.stringify([[["snAcKc", JSON.stringify([id, token, null, key]), null, "generic"]]]);
      const pr = await fetch("https://photos.google.com/_/PhotosUi/data/batchexecute", {
        method: "POST", body: "f.req=" + encodeURIComponent(freq),
        headers: { "User-Agent": UA, "Content-Type": "application/x-www-form-urlencoded;charset=UTF-8" },
      });
      const line = (await pr.text()).split("\n").find((l) => l.startsWith('[["wrb.fr"'));
      if (!line) break;
      const inner = JSON.parse(JSON.parse(line)[0][2]);
      const before = photos.length;
      add(inner[1]);
      if (photos.length === before) break;
      token = inner[2];
    }
  }
  if (shareId && shareKey) for (const p of photos) p.link = "https://photos.google.com/share/" + shareId + "/photo/" + p.gid + "?key=" + shareKey;
  const res = { photos, album: env.GOOGLE_ALBUM };
  // Keep the page's copy at most 5 min old (the cron refreshes it).
  ctx.waitUntil(caches.default.put(cacheKey, new Response(JSON.stringify(res), { headers: { "Cache-Control": "max-age=" + (fresh ? 600 : 1800) } })));
  return res;
}

// Serves a photo, thumbnail or video. Supports Range requests (iPhone Safari needs them to play videos).
async function image(env, key, priv, req) {
  const range = req && req.headers.get("Range");
  const o = await env.PHOTOS.get(store.key(key), range ? { range: req.headers } : undefined);
  if (!o) return err(404, "not found");
  const h = { "Content-Type": o.httpMetadata?.contentType || "image/jpeg", "Accept-Ranges": "bytes",
    "Cache-Control": priv ? "private, max-age=86400" : "no-store", "X-Robots-Tag": "noindex" };
  if (range && o.range && o.body) {
    const off = o.range.suffix !== undefined ? o.size - o.range.suffix : (o.range.offset || 0);
    const len = o.range.suffix !== undefined ? o.range.suffix : (o.range.length ?? o.size - off);
    h["Content-Range"] = "bytes " + off + "-" + (off + len - 1) + "/" + o.size;
    return new Response(o.body, { status: 206, headers: h });
  }
  return new Response(o.body, { headers: h });
}

async function sign(env, id) {
  const k = await crypto.subtle.importKey("raw", new TextEncoder().encode("thumb:" + env.UPLOAD_KEY),
    { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const s = new Uint8Array(await crypto.subtle.sign("HMAC", k, new TextEncoder().encode(id)));
  return [...s.slice(0, 12)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function same(a, b) { // length-independent comparison
  if (typeof a !== "string" || typeof b !== "string" || !b) return false;
  let d = a.length ^ b.length;
  for (let i = 0; i < b.length; i++) d |= (a.charCodeAt(i % (a.length || 1)) || 0) ^ b.charCodeAt(i);
  return d === 0;
}

const idOf = (key) => key.slice(key.indexOf(":") + 1);
const isJpeg = (buf) => { const b = new Uint8Array(buf, 0, 3); return b[0] === 0xff && b[1] === 0xd8 && b[2] === 0xff; };
const SEC = { "X-Robots-Tag": "noindex, nofollow", "Referrer-Policy": "no-referrer", "X-Content-Type-Options": "nosniff" };
const json = (o) => new Response(JSON.stringify(o), { headers: { "Content-Type": "application/json", "Cache-Control": "no-store", ...SEC } });
const err = (status, msg) => new Response(JSON.stringify({ error: msg }), { status, headers: { "Content-Type": "application/json", ...SEC } });
const text = (t) => new Response(t, { headers: { "Content-Type": "text/plain" } });
const png = (b) => new Response(b, { headers: { "Content-Type": "image/png", "Cache-Control": "public, max-age=604800" } });
// Minimal service worker: lets Android install the page as an app. It caches nothing (always online, always fresh).
const SW = "self.addEventListener('install',()=>self.skipWaiting());self.addEventListener('activate',e=>e.waitUntil(self.clients.claim()));self.addEventListener('fetch',()=>{});";
// Android: the installed app opens "/" and finds the family key remembered on the phone (localStorage).
// iPhone gets no manifest (see page), so its home-screen icon keeps the full link with the key.
// Per-family names come from the SITE_TITLE / SHORT_NAME vars in families/<name>/wrangler.toml.
const title = (env) => esc(env.SITE_TITLE || "Family Frame"), short = (env) => esc(env.SHORT_NAME || "Family Frame");
const esc = (s) => String(s).replace(/[&<>"]/g, (ch) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", "\"": "&quot;" })[ch]);
const manifest = (env) => new Response(JSON.stringify({
  id: "/", start_url: "/", scope: "/", name: env.SITE_TITLE || "Family Frame", short_name: env.SHORT_NAME || "Family Frame", display: "standalone", orientation: "portrait",
  background_color: "#f6f1ea", theme_color: "#f6f1ea",
  icons: [{ src: "/icon-192.png", sizes: "192x192", type: "image/png" }, { src: "/icon-512.png", sizes: "512x512", type: "image/png" },
    { src: "/icon-512.png", sizes: "512x512", type: "image/png", purpose: "maskable" }],
}), { headers: { "Content-Type": "application/manifest+json" } });
const page = (env) => new Response(PAGE.replaceAll("{{TITLE}}", title(env)).replaceAll("{{SHORT}}", short(env)), { headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-cache", ...SEC,
  "Content-Security-Policy": "default-src 'self'; img-src 'self' blob: data: https://lh3.googleusercontent.com; media-src 'self' blob: https://*.googleusercontent.com https://*.googlevideo.com; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; connect-src 'self'; manifest-src 'self'; frame-ancestors 'none'; base-uri 'none'" } });
