"use strict";
// Onda Server's page: sign in, connect Proton Drive, choose folders, and (admins) update the server and manage users. Built from the DOM only
// with textContent, so names and paths from Drive can't inject anything.

const main = document.getElementById("main");
let poll = null;

function el(tag, props, ...kids) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(props || {})) {
    if (k.startsWith("on")) e.addEventListener(k.slice(2), v);
    else if (k === "class") e.className = v;
    else if (v !== false && v != null) e.setAttribute(k, v === true ? "" : v);
  }
  for (const k of kids.flat(Infinity)) if (k != null && k !== false) e.append(k instanceof Node ? k : String(k));
  return e;
}

async function api(path, body, method) {
  const opts = { method: method || (body ? "POST" : "GET"), credentials: "same-origin" };
  if (opts.method !== "GET") { opts.headers = { "Content-Type": "application/json" }; opts.body = JSON.stringify(body || {}); }
  const r = await fetch("/api/" + path, opts);
  const data = await r.json().catch(() => ({}));
  if (!r.ok) throw Object.assign(new Error(data.error || "Something went wrong."), { status: r.status });
  return data;
}

function when(ts) {
  if (!ts) return "never";
  const m = Math.round((Date.now() / 1000 - ts) / 60);
  return m < 1 ? "just now" : m < 60 ? `${m} min ago` : m < 1440 ? `${Math.round(m / 60)} h ago` : new Date(ts * 1000).toLocaleDateString();
}

function form(fields, submit, label, extra) {
  const err = el("p", { class: "bad", role: "alert" });
  const inputs = {};
  const f = el("form", { onsubmit: async (e) => {
    e.preventDefault();
    err.textContent = "";
    const btn = f.querySelector("button[type=submit]");
    btn.disabled = true;
    try { await submit(Object.fromEntries(Object.entries(inputs).map(([k, i]) => [k, i.type === "checkbox" ? i.checked : i.value]))); }
    catch (x) { err.textContent = x.message; }
    finally { btn.disabled = false; }
  } },
    fields.map(([key, text, type, attrs]) => {
      const id = "f-" + key + "-" + Math.random().toString(36).slice(2, 7);
      const i = inputs[key] = el("input", Object.assign({ id, name: key, type: type || "text" }, attrs || {}));
      return type === "checkbox" ? el("label", { class: "check", for: id }, i, text) : [el("label", { for: id }, text), i];
    }),
    err, el("div", { class: "actions" }, el("button", { type: "submit" }, label), extra || null));
  return f;
}

function show(...sections) {
  main.replaceChildren(...sections);
}

async function start() {
  clearTimeout(poll);
  const st = await api("status");
  if (st.setup) return setup();
  try { render(await api("me")); }
  catch (x) { if (x.status === 401) login(); else show(el("section", {}, el("p", { class: "bad" }, x.message))); }
}

function setup() {
  document.getElementById("who").textContent = "";
  show(el("section", {},
    el("h2", {}, "Welcome"),
    el("p", { class: "dim" }, "Create the admin account. You'll add the other users after."),
    form([["name", "Name", "text", { autocomplete: "username", required: true }],
          ["password", "Password (8 characters or more)", "password", { autocomplete: "new-password", required: true, minlength: 8 }]],
      async (v) => { await api("setup", { name: v.name, password: v.password }); start(); }, "Create")));
}

function login() {
  document.getElementById("who").textContent = "";
  show(el("section", {},
    el("h2", {}, "Sign in"),
    form([["name", "Name", "text", { autocomplete: "username", required: true }],
          ["password", "Password", "password", { autocomplete: "current-password", required: true }]],
      async (v) => { await api("login", { name: v.name, password: v.password }); start(); }, "Sign in")));
}

function render(me) {
  document.getElementById("who").replaceChildren(el("span", { class: "dim" }, me.name + " "),
    el("button", { class: "quiet", onclick: async () => { await api("logout", {}); start(); } }, "Sign out"));
  const parts = [proton(me)];
  if (me.proton.proton === "connected") parts.push(folders(me), library(me));
  if (me.shared.length) parts.push(el("section", {}, el("h2", {}, "Shared with you"),
    me.shared.map((s) => el("div", { class: "row" }, el("span", { class: "grow" }, `${s.owner}'s Proton Drive`), el("span", { class: "dim" }, `${s.songs} songs`)))));
  parts.push(apps(me), account(me));
  if (me.admin) parts.push(el("section", { id: "update" }, el("h2", {}, "Server update"), el("p", { class: "dim" }, "Loading…")),
    el("section", { id: "users" }, el("h2", {}, "Users"), el("p", { class: "dim" }, "Loading…")));
  show(...parts);
  if (me.admin) { serverUpdate(); users(me); }
  const busy = me.proton.proton === "waiting" || me.library.scanning || me.library.indexing;
  poll = setTimeout(refresh, busy ? 3000 : 30000);
}

async function refresh() {
  if (document.querySelector("input:focus") || document.getElementById("browser")) { poll = setTimeout(refresh, 3000); return; }
  try { render(await api("me")); } catch (x) { if (x.status === 401) login(); }
}

function proton(me) {
  const p = me.proton;
  const s = el("section", {}, el("h2", {}, "Proton Drive"));
  const act = async (fn) => { try { await fn(); } catch (x) { alert(x.message); } refresh(); };
  if (p.proton === "waiting") {
    s.append(el("p", {}, "Sign in on Proton's page with the account whose music you want here. This page updates when you're done."),
      el("div", { class: "actions" },
        p.signInUrl ? el("a", { class: "button", href: p.signInUrl, target: "_blank", rel: "noopener noreferrer" }, "Open Proton sign-in") : null,
        el("button", { class: "quiet", onclick: () => act(() => api("proton/cancel", {})) }, "Cancel")));
  } else if (p.proton === "connected") {
    s.append(el("p", { class: "ok" }, "Connected."),
      el("div", { class: "actions" }, el("button", { class: "quiet", onclick: () => {
        if (confirm("Disconnect Proton Drive? Your songs stop playing from this server until you connect again.")) act(() => api("proton/disconnect", {}));
      } }, "Disconnect")));
  } else {
    s.append(
      p.proton === "problem" ? el("p", { class: "bad" }, p.problem || "Proton Drive can't be reached.") :
        el("p", { class: "dim" }, p.proton === "unknown" ? "Checking…" : "Not connected. You sign in on Proton's own page; this server never sees your Proton password."),
      el("div", { class: "actions" }, el("button", { onclick: async (e) => {
        e.target.disabled = true;
        try { await api("proton/connect", {}); }
        catch (x) { alert(x.message); }
        refresh();
      } }, "Connect Proton Drive")));
  }
  return s;
}

function folders(me) {
  const s = el("section", {}, el("h2", {}, "Music folders"));
  const save = async (list) => { try { render(await api("folders", { folders: list })); } catch (x) { alert(x.message); } };
  if (!me.folders.length) s.append(el("p", { class: "dim" }, "Choose the Drive folders with your music. Folders inside them count too."));
  for (const f of me.folders) s.append(el("div", { class: "row" }, el("span", { class: "grow" }, f.replace(/^\/my-files/, "My files")),
    el("button", { class: "quiet", onclick: () => save(me.folders.filter((x) => x !== f)) }, "Remove")));
  const box = el("div");
  s.append(box, el("div", { class: "actions" }, el("button", { onclick: () => browse(box, "/my-files", (p) => save([...me.folders, p])) }, "Add a folder")));
  return s;
}

async function browse(box, path, pick) {
  box.replaceChildren(el("p", { class: "dim", id: "browser" }, "Loading…"));
  let r;
  try { r = await api("proton/folders?path=" + encodeURIComponent(path)); }
  catch (x) { box.replaceChildren(el("p", { class: "bad", id: "browser" }, x.message)); return; }
  const names = r.path.split("/").filter(Boolean);
  const crumbs = el("div", { class: "crumbs" }, names.map((n, i) => {
    const to = "/" + names.slice(0, i + 1).join("/");
    return [i ? el("span", { class: "dim" }, "/") : null, el("button", { onclick: () => browse(box, to, pick) }, i ? n : "My files")];
  }));
  box.replaceChildren(el("div", { id: "browser" }, crumbs,
    r.folders.length ? r.folders.map((n) => el("button", { class: "folder", onclick: () => browse(box, r.path + "/" + n, pick) }, "📁 " + n))
      : el("p", { class: "dim" }, "No folders in here."),
    el("p", { class: "dim small" }, `${r.songs} files right in this folder.`),
    el("div", { class: "actions" }, el("button", { onclick: () => pick(r.path) }, "Use this folder"),
      el("button", { class: "quiet", onclick: () => box.replaceChildren() }, "Cancel"))));
}

function library(me) {
  const l = me.library;
  const doing = l.scanning ? "Looking for songs…" : l.indexing ? "Reading each song's details (one at a time, pausing while someone listens)…" : null;
  return el("section", {}, el("h2", {}, "Library"),
    el("p", {}, `${l.songs} songs · ${l.withDetails} with all their details`),
    doing ? el("p", { class: "dim" }, doing) : el("p", { class: "dim" }, "Last looked " + when(l.scanned) + "."),
    l.problem ? el("p", { class: "bad" }, l.problem) : null,
    el("label", { class: "check" }, el("input", { type: "checkbox", checked: me.writeTags, onchange: async (e) => {
      try { await api("me", { writeTags: e.target.checked }); } catch (x) { alert(x.message); }
    } }), "Write missing details (title, artist, album, cover) into the song files on Drive"),
    el("p", { class: "dim small" }, "Drive keeps the previous version of each changed file. All details also go to Onda/onda-library.json in your Drive."),
    el("div", { class: "actions" }, el("button", { class: "quiet", disabled: !!doing, onclick: async () => { await api("scan", {}); refresh(); } }, "Look for new songs now")));
}

function apps(me) {
  return el("section", {}, el("h2", {}, "Listen in Onda"),
    el("p", {}, "In Onda on your phone or PC: Settings → Music server, then:"),
    el("p", {}, "Address ", el("code", {}, location.origin), " · your name ", el("code", {}, me.name), " · your password"),
    el("p", { class: "dim small" }, "Works on your home Wi-Fi and over your VPN. Other Subsonic apps work too."));
}

function account(me) {
  const s = el("section", {}, el("h2", {}, "Your account"));
  s.append(form([["old", "Current password", "password", { autocomplete: "current-password", required: true }],
                 ["password", "New password (8 characters or more)", "password", { autocomplete: "new-password", required: true, minlength: 8 }]],
    async (v) => { await api("me", { old: v.old, password: v.password }); alert("Password changed. Sign in again in Onda on your phone and PC."); start(); },
    "Change password"));
  s.append(el("h2", { style: "margin-top:24px" }, "Signed-in browsers"),
    ...me.devices.map((d) => el("div", { class: "row" }, el("span", { class: "grow" }, d.device), el("span", { class: "dim small" }, "used " + when(d.used)),
      el("button", { class: "quiet", onclick: async () => { await api("devices/" + d.id, {}, "DELETE"); refresh(); } }, "Sign out"))),
    el("p", { class: "dim small" }, "After a password change, sign in again in Onda on your phone and PC."));
  return s;
}

const INSTALL = "curl -fsSLo onda-update.sh https://raw.githubusercontent.com/RealKHFan/Onda/main/server/onda-update.sh && sudo sh onda-update.sh --install";
let updating = null;

async function serverUpdate() {
  const s = document.getElementById("update");
  if (!s) return;
  let u;
  try { u = await api("update"); } catch (x) { s.replaceChildren(el("h2", {}, "Server update"), el("p", { class: "bad" }, x.message)); return; }
  const busy = u.requested || u.state === "running";
  const last = u.state && !busy ? el("p", { class: u.state === "failed" ? "bad" : "dim" }, `${u.message} (${when(u.at)})`) : null;
  s.replaceChildren(el("h2", {}, "Server update"),
    el("p", {}, "Onda Server " + u.version),
    busy ? el("p", { class: "dim" }, "Updating… This page comes back by itself when the server runs again.") : last,
    u.button
      ? el("div", { class: "actions" }, el("button", { disabled: busy, onclick: async () => {
          try { await api("update", {}); waitForUpdate(u.version); } catch (x) { alert(x.message); }
          serverUpdate();
        } }, "Update now"))
      : el("p", { class: "dim small" }, "For an Update now button here, run this once in a terminal on the machine the server runs on: ",
          el("code", {}, INSTALL)),
    el("p", { class: "dim small" }, "Or update there with: ", el("code", {}, "sudo onda-update"), ". Your users, sign-ins and songs stay."));
  if (busy) waitForUpdate(u.version);
}

// While an update runs the server goes away for a moment; when it's back with another version the page starts over.
function waitForUpdate(from) {
  if (updating) return;
  updating = setInterval(async () => {
    try {
      if ((await api("status")).version !== from) { clearInterval(updating); updating = null; start(); return; }
      const u = await api("update");
      if (!u.requested && u.state !== "running") { clearInterval(updating); updating = null; serverUpdate(); }
    } catch (x) { /* restarting: try again */ }
  }, 3000);
}

async function users(me) {
  const s = document.getElementById("users");
  let list;
  try { list = await api("users"); } catch (x) { s.replaceChildren(el("h2", {}, "Users"), el("p", { class: "bad" }, x.message)); return; }
  const state = { connected: "Proton Drive connected", signedOut: "Proton Drive not connected", waiting: "signing in to Proton", problem: "Proton Drive problem", unknown: "checking" };
  const act = async (fn) => { try { await fn(); } catch (x) { alert(x.message); } users(me); };
  s.replaceChildren(el("h2", {}, "Users"),
    el("p", { class: "dim small" }, "Each user connects their own Proton Drive. Tick whose songs someone may also listen to."),
    ...list.map((u) => el("div", { class: "row" },
      el("div", { class: "grow" },
        el("div", {}, u.name, " ", u.admin ? el("span", { class: "badge" }, "admin") : null),
        el("div", { class: "dim small" }, `${state[u.proton] || u.proton} · ${u.songs} songs`),
        list.length > 1 ? el("div", { class: "small" }, "Also listens to: ", list.filter((o) => o.name !== u.name).map((o) =>
          el("label", { class: "check", style: "display:inline-flex;margin:4px 12px 0 0" }, el("input", { type: "checkbox", checked: u.listensTo.includes(o.name),
            onchange: (e) => act(() => api("users/" + encodeURIComponent(u.name), {
              listensTo: e.target.checked ? [...u.listensTo, o.name] : u.listensTo.filter((x) => x !== o.name) })) }), o.name))) : null),
      el("button", { class: "quiet", onclick: () => {
        const pw = prompt(`New password for ${u.name} (8 characters or more):`);
        if (pw) act(() => api("users/" + encodeURIComponent(u.name), { password: pw }));
      } }, "Reset password"),
      el("button", { class: "quiet", onclick: () => act(() => api("users/" + encodeURIComponent(u.name), { admin: !u.admin })) }, u.admin ? "Remove admin" : "Make admin"),
      u.name !== me.name ? el("button", { class: "danger", onclick: () => {
        if (confirm(`Delete ${u.name}? Their Proton sign-in and cached songs on this server go too. Their Drive isn't touched.`))
          act(() => api("users/" + encodeURIComponent(u.name), {}, "DELETE"));
      } }, "Delete") : null)),
    el("h2", { style: "margin-top:24px" }, "Add a user"),
    form([["name", "Name", "text", { autocomplete: "off", required: true }],
          ["password", "Password (8 characters or more)", "password", { autocomplete: "new-password", required: true, minlength: 8 }],
          ["admin", "Admin (can manage users)", "checkbox"]],
      async (v) => { await api("users", v); users(me); }, "Add"));
}

start().catch((x) => show(el("section", {}, el("p", { class: "bad" }, "Can't reach the server: " + x.message))));
